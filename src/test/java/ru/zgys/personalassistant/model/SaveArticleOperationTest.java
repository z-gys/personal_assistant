package ru.zgys.personalassistant.model;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static ru.zgys.personalassistant.model.LinkOperationFixture.completion;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import ru.zgys.personalassistant.telegram.TelegramHandler;
import ru.zgys.personalassistant.telegram.TelegramOperation;

class SaveArticleOperationTest {
    private static final String ORIGINAL = "https://example.test/article";
    private static final String DUPLICATE = "Статья уже сохранена.";
    private static final String UNAVAILABLE = "Не удалось прочитать статью по ссылке. Попробуйте позже.";
    private static final String SELECTED = """
            {"status":"selected","section_id":"s2","title":"Журнал SQLite",
             "key_points":["SQLite пишет изменения в отдельный журнал.","Читатели могут работать одновременно с записью."]}
            """;

    @TempDir
    Path vault;

    @Test
    void publishesARussianNoteInTheExistingSectionWithTheSubmittedUrl() throws IOException {
        Path section = sections();
        Files.writeString(vault.resolve("Упоминание.md"), "Материал для чтения " + ORIGINAL + "?edition=2#part");
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource(ORIGINAL + "?edition=2").andRespond(withSuccess("""
                    <title>SQLite journal</title><nav>Top navigation</nav>
                    <div>Subscribe to our newsletter</div>
                    <article>Related teaser</article>
                    <main><article><p>SQLite records changes in a separate log.</p>
                    <p>Readers can continue during writes.</p></article></main>
                    """, MediaType.TEXT_HTML));
            fixture.expectCompletion().andExpect(request -> {
                var json = new ObjectMapper();
                var body = json.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                var input = json.readTree(body.at("/messages/1/content").asText());
                assertThat(input.path("sections")).isEqualTo(json.readTree("""
                        [{"id":"s1","path":"Книги"},{"id":"s2","path":"Разработка"}]
                        """));
                assertThat(input.path("text").asText()).contains("SQLite records changes in a separate log.",
                        "Readers can continue during writes.")
                        .doesNotContain("Top navigation", "Subscribe to our newsletter", "Related teaser");
            }).andRespond(completion(SELECTED));

            var prepared = prepare(fixture, 42, "  HTTPS://EXAMPLE.TEST/article?edition=2#part  ");
            Path note = section.resolve("Журнал SQLite.md");
            assertThat(note).doesNotExist();
            assertThat(prepared.publish().text()).isEqualTo("Сохранил статью в Obsidian.");
            assertThat(Files.readString(note)).contains(
                    "article_url: 'HTTPS://EXAMPLE.TEST/article?edition=2#part'",
                    "article_telegram_update_id: 42", "# Журнал SQLite",
                    "- SQLite пишет изменения в отдельный журнал.",
                    "- Читатели могут работать одновременно с записью.");
        }
    }

    @Test
    void rejectsMixedLanguagePointsAndAnEnglishTitleBeforeWriting() throws IOException {
        Path section = sections();
        try (var fixture = new LinkOperationFixture(vault)) {
            expectSource(fixture);
            fixture.expectCompletion().andRespond(completion(SELECTED.replace("Читатели могут работать одновременно с записью.",
                    "Readers can work concurrently.")));
            fixture.expectCompletion().andRespond(completion(SELECTED.replace("Журнал SQLite", "How the journal works")));
            assertThatThrownBy(() -> prepare(fixture, 42, ORIGINAL)).isInstanceOf(ModelException.class);
            assertThat(section).isEmptyDirectory();
        }
    }

    @Test
    void recognizesTheSourcePropertyInAMovedNoteBeforeDownloadingTheOriginal() throws IOException {
        Path originalNote = Files.writeString(vault.resolve("Статья.md"), """
                ---
                article_url: '  https://example.test/article?edition=2#part  '
                ---

                Текст, который исправил владелец.
                """);
        Path archive = Files.createDirectories(vault.resolve("Архив/Старые"));
        Path moved = Files.move(originalNote, archive.resolve("Журнал с правками.md"));
        Files.write(moved, new byte[] {(byte) 0xff}, StandardOpenOption.APPEND);
        byte[] old = Files.readAllBytes(moved);
        try (var fixture = new LinkOperationFixture(vault)) {
            assertThat(prepare(fixture, 42, "HTTPS://EXAMPLE.TEST/article?edition=2#part").publish().text())
                    .isEqualTo(DUPLICATE);
            assertThat(Files.readAllBytes(moved)).isEqualTo(old);
            assertThat(originalNote).doesNotExist();
        }
    }

    @Test
    void comparesUrlPathQueryAndFragmentExactly() throws IOException {
        Files.writeString(vault.resolve("Статья.md"), """
                ---
                article_url: 'https://example.test/Article?a=1&b=2#part'
                ---
                """);
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource("https://example.test/article?a=1&b=2").andRespond(withResourceNotFound());
            fixture.expectSource("https://example.test/Article?b=2&a=1").andRespond(withResourceNotFound());
            fixture.expectSource("https://example.test/Article?a=1&b=2").andRespond(withResourceNotFound());
            assertThat(prepare(fixture, 42, "https://example.test/article?a=1&b=2#part").publish().text())
                    .isEqualTo(UNAVAILABLE);
            assertThat(prepare(fixture, 43, "https://example.test/Article?b=2&a=1#part").publish().text())
                    .isEqualTo(UNAVAILABLE);
            assertThat(prepare(fixture, 44, "https://example.test/Article?a=1&b=2#another").publish().text())
                    .isEqualTo(UNAVAILABLE);
        }
    }

    @Test
    void reportsAnUnavailableOriginalWithoutWritingAndCanSaveAfterRecovery() throws IOException {
        Path section = sections();
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource(ORIGINAL).andRespond(withResourceNotFound());
            fixture.expectSource(ORIGINAL).andRespond(withException(new IOException("source offline")));
            fixture.expectSource(ORIGINAL).andRespond(withSuccess("""
                    <title>SQLite journal</title><meta name="description" content="Journal mode">
                    <nav>Top navigation</nav><main><script>window.app = {};</script></main>
                    """, MediaType.TEXT_HTML));
            for (long update = 42; update <= 44; update++) {
                assertThat(prepare(fixture, update, ORIGINAL).publish().text()).isEqualTo(UNAVAILABLE);
                assertThat(section).isEmptyDirectory();
            }
        }
        try (var recovered = new LinkOperationFixture(vault)) {
            expectAvailableArticle(recovered);
            assertThat(prepare(recovered, 45, ORIGINAL).publish().text()).isEqualTo("Сохранил статью в Obsidian.");
            assertThat(section.resolve("Журнал SQLite.md")).isRegularFile();
        }
    }

    @Test
    void skipsAReplayedUpdateAfterRestartEvenWhenItsUrlWasEdited() throws IOException {
        Path note = sections().resolve("Журнал SQLite.md");
        try (var fixture = new LinkOperationFixture(vault)) {
            expectAvailableArticle(fixture);
            prepare(fixture, 42, ORIGINAL).publish();
        }
        String edited = Files.readString(note).replace(ORIGINAL, ORIGINAL + "-new");
        Files.writeString(note, edited);
        try (var restarted = new LinkOperationFixture(vault)) {
            assertThat(prepare(restarted, 42, ORIGINAL).publish().text()).isEqualTo(DUPLICATE);
            assertThat(Files.readString(note)).isEqualTo(edited);
            try (var files = Files.list(note.getParent())) {
                assertThat(files.toList()).containsExactly(note);
            }
        }
    }

    @Test
    void writesOneNoteForTwoConcurrentPublicationsAndKeepsANoteWithTheSameTitle() throws Exception {
        Path section = sections();
        Path previous = Files.writeString(section.resolve("Журнал SQLite.md"), "Заметка владельца.");
        try (var fixture = new LinkOperationFixture(vault)) {
            expectAvailableArticle(fixture);
            expectAvailableArticle(fixture);
            var first = prepare(fixture, 42, ORIGINAL);
            var second = prepare(fixture, 43, ORIGINAL);
            var start = new CyclicBarrier(2);
            try (var workers = Executors.newFixedThreadPool(2)) {
                var firstReply = workers.submit(() -> {
                    start.await(5, SECONDS);
                    return first.publish().text();
                });
                var secondReply = workers.submit(() -> {
                    start.await(5, SECONDS);
                    return second.publish().text();
                });
                assertThat(List.of(firstReply.get(5, SECONDS), secondReply.get(5, SECONDS)))
                        .containsExactlyInAnyOrder("Сохранил статью в Obsidian.", DUPLICATE);
            }
            assertThat(Files.readString(previous)).isEqualTo("Заметка владельца.");
            Path article = section.resolve("Журнал SQLite (2).md");
            assertThat(Files.readString(article)).contains("article_url: '" + ORIGINAL + "'");
            if (section.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                assertThat(Files.getPosixFilePermissions(article)).isEqualTo(Files.getPosixFilePermissions(previous));
            }
            try (var files = Files.list(section)) {
                assertThat(files.toList()).containsExactlyInAnyOrder(previous, article);
            }
        }
    }

    @Test
    void leavesTheVaultUntouchedWhenTheModelReturnsAnUnknownSection() throws IOException {
        Path section = sections();
        try (var fixture = new LinkOperationFixture(vault)) {
            expectSource(fixture);
            expectSource(fixture);
            fixture.expectCompletion().andRespond(completion(
                    SELECTED.replace("\"selected\"", "\"ambiguous\"").replace("\"s2\"", "\"unknown\"")));
            fixture.expectCompletion().andRespond(completion(SELECTED.replace("\"s2\"", "\"../outside\"")));
            assertThatThrownBy(() -> prepare(fixture, 42, ORIGINAL)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> prepare(fixture, 43, ORIGINAL)).isInstanceOf(IllegalStateException.class);
            assertThat(section).isEmptyDirectory();
            assertThat(vault.resolve("Книги")).isEmptyDirectory();
        }
    }

    @Test
    void aReplayedCommandCannotBypassAnAlreadyProposedSection() throws IOException {
        Path section = sections();
        try (var fixture = new LinkOperationFixture(vault)) {
            expectSource(fixture);
            fixture.expectCompletion().andRespond(completion(SELECTED.replace("\"selected\"", "\"ambiguous\"")));
            expectAvailableArticle(fixture);
            var ambiguous = prepare(fixture, 42, ORIGINAL);
            var selected = prepare(fixture, 42, ORIGINAL);

            var offer = ambiguous.publish();
            assertThat(offer.text()).isEqualTo("Сохранить статью в раздел „Разработка“?");
            assertThat(selected.publish()).isEqualTo(offer);
            assertThat(section).isEmptyDirectory();
        }
    }

    @Test
    void doesNotRecreateASectionRemovedBeforePublication() throws IOException {
        Path removed = sections();
        try (var fixture = new LinkOperationFixture(vault)) {
            expectAvailableArticle(fixture);
            var prepared = prepare(fixture, 42, ORIGINAL);
            Files.delete(removed);

            assertThatThrownBy(prepared::publish).isInstanceOf(UncheckedIOException.class);
            assertThat(removed).doesNotExist();
            assertThat(vault.resolve("Книги")).isEmptyDirectory();
        }
    }

    private Path sections() throws IOException {
        Files.createDirectory(vault.resolve("Книги"));
        return Files.createDirectory(vault.resolve("Разработка"));
    }

    private static void expectAvailableArticle(LinkOperationFixture fixture) {
        expectSource(fixture);
        fixture.expectCompletion().andRespond(completion(SELECTED));
    }

    private static void expectSource(LinkOperationFixture fixture) {
        fixture.expectSource(ORIGINAL).andRespond(withSuccess("SQLite records changes in a log.", MediaType.TEXT_PLAIN));
    }

    private static TelegramOperation.PreparedResult prepare(LinkOperationFixture fixture, long updateId, String url) {
        var operation = fixture.operation(TelegramOperation.Command.SAVE_ARTICLE);
        return operation.prepare().apply(new TelegramHandler.Request("owner", updateId), url);
    }
}
