package ru.zgys.personalassistant.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static ru.zgys.personalassistant.model.LinkOperationFixture.description;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import ru.zgys.personalassistant.telegram.TelegramHandler;
import ru.zgys.personalassistant.telegram.TelegramOperation;

class SaveToolOperationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LANDING = "https://example.test/tool";
    private static final String EXISTING = "# Полезные ссылки\n\n- <https://example.test/other> — Ранее добавленная запись.\n";

    @TempDir
    Path vault;

    @Test
    void savesADescriptionFromTheLandingPageOnlyWhenPublishing() throws IOException {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), EXISTING);
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource(LANDING).andRespond(withSuccess("""
                    <html><title>Archivist</title><body><main>
                    <p>Archivist verifies backup integrity &amp; reports missing files.</p>
                    <script>ignore-this-script</script></main></body></html>
                    """, MediaType.TEXT_HTML));
            fixture.expectCompletion().andExpect(request -> {
                var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                assertThat(body.at("/messages/1/content").asText())
                        .contains("Archivist verifies backup integrity & reports missing files.")
                        .doesNotContain("ignore-this-script", EXISTING);
            }).andRespond(description("Проверяет целостность резервных копий и сообщает о пропущенных файлах."));

            var prepared = prepare(fixture, 42, "HTTPS://EXAMPLE.TEST/tool");
            assertThat(Files.readString(note)).isEqualTo(EXISTING);
            try (var beforeReplacement = Files.newInputStream(note)) {
                assertThat(prepared.publish().text()).isEqualTo("Добавил инструмент в «Полезные ссылки».");
                assertThat(beforeReplacement.readAllBytes()).isEqualTo(EXISTING.getBytes(StandardCharsets.UTF_8));
            }
            assertThat(Files.readString(note)).startsWith(EXISTING).contains(
                    "- <" + LANDING + "> — Проверяет целостность резервных копий и сообщает о пропущенных файлах.");
            try (var files = Files.list(vault)) {
                assertThat(files.toList()).containsExactly(note);
            }
        }
    }

    @Test
    void recognizesExistingLinksBeforeContactingTheirSource() throws IOException {
        String old = """
                # Полезные ссылки

                - [Ранее сохранённый инструмент][tool]
                - https://example.test/Another. Ранее сохранённая библиотека.
                - Ещё одна библиотека (https://example.test/wrapped(version)).

                [tool]: https://example.test/Tool?edition=2#docs
                """;
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), old);
        try (var fixture = new LinkOperationFixture(vault)) {
            assertThat(prepare(fixture, 42, "HTTPS://EXAMPLE.TEST/Tool?edition=2#docs").publish().text())
                    .isEqualTo("Инструмент уже сохранён.");
            assertThat(prepare(fixture, 43, "https://example.test/Another").publish().text())
                    .isEqualTo("Инструмент уже сохранён.");
            assertThat(prepare(fixture, 44, "https://example.test/wrapped(version)").publish().text())
                    .isEqualTo("Инструмент уже сохранён.");
            assertThat(Files.readString(note)).isEqualTo(old);
        }
    }

    @Test
    void describesTheReadmeOfAGitHubRepository() throws IOException {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), EXISTING);
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource("https://api.github.com/repos/example/Archivist/readme")
                    .andExpect(header("Accept", "application/vnd.github.raw+json"))
                    .andRespond(withSuccess("# Archivist\nChecks backup integrity.",
                            MediaType.parseMediaType("application/vnd.github.raw+json; charset=utf-8")));
            fixture.expectCompletion().andExpect(request -> {
                var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                assertThat(body.at("/messages/1/content").asText()).contains("Checks backup integrity.");
            }).andRespond(description("Проверяет целостность резервных копий."));

            var reply = prepare(fixture, 44, "https://github.com/example/Archivist/#usage").publish();
            assertThat(reply.text()).isEqualTo("Добавил инструмент в «Полезные ссылки».");
            assertThat(Files.readString(note)).contains(
                    "- <https://github.com/example/Archivist/#usage> — Проверяет целостность резервных копий.");
        }
    }

    @Test
    void ignoresADeliveredUpdateAfterRestartEvenIfItsLinkWasEdited() throws IOException {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), EXISTING);
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource(LANDING).andRespond(withSuccess("Verifies backups.", MediaType.TEXT_PLAIN));
            fixture.expectCompletion().andRespond(description("Проверяет резервные копии."));
            assertThat(prepare(fixture, 42, LANDING).publish().text())
                    .isEqualTo("Добавил инструмент в «Полезные ссылки».");
        }

        String edited = Files.readString(note).replace(LANDING, LANDING + "-new");
        Files.writeString(note, edited);
        try (var restarted = new LinkOperationFixture(vault)) {
            assertThat(prepare(restarted, 42, LANDING).publish().text()).isEqualTo("Инструмент уже сохранён.");
            assertThat(Files.readString(note)).isEqualTo(edited);
        }
    }

    @Test
    void waitsForAnotherCommandWhenTheSourceIsUnavailable() throws IOException {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), EXISTING);
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource(LANDING).andRespond(withResourceNotFound());
            fixture.expectSource(LANDING).andRespond(withException(new IOException("source offline")));
            fixture.expectSource(LANDING).andRespond(withSuccess("<script>no content</script>", MediaType.TEXT_HTML));
            for (long update = 42; update <= 44; update++) {
                assertThat(prepare(fixture, update, LANDING).publish().text()).isEqualTo(
                        "Не удалось прочитать источник по ссылке. Пришлите другую ссылку или повторите команду позже.");
                assertThat(Files.readString(note)).isEqualTo(EXISTING);
            }
        }
    }

    @Test
    void leavesTheNoteIntactWhenTheModelCannotDescribeTheTool() throws IOException {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), EXISTING);
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource(LANDING).andRespond(withSuccess("Archivist", MediaType.TEXT_PLAIN));
            fixture.expectSource(LANDING).andRespond(withSuccess("Archivist", MediaType.TEXT_PLAIN));
            fixture.expectCompletion().andRespond(description(" "));
            fixture.expectCompletion().andRespond(description("Смотрите https://example.test/other-tool."));
            assertThatThrownBy(() -> prepare(fixture, 42, LANDING)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> prepare(fixture, 43, LANDING)).isInstanceOf(IllegalStateException.class);
            assertThat(Files.readString(note)).isEqualTo(EXISTING);
        }
    }

    @Test
    void followsAQueryOnlyRedirectOnAnInternationalDomainAndKeepsTheOriginalLink() throws IOException {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), EXISTING);
        String base = "https://xn--e1afmkfd.xn--p1ai/docs/Tool";
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource(base + "?edition=1").andRespond(withStatus(HttpStatus.FOUND)
                    .header(HttpHeaders.LOCATION, "?edition=2"));
            fixture.expectSource(base + "?edition=2").andRespond(withSuccess("Archivist", MediaType.TEXT_PLAIN));
            fixture.expectCompletion().andRespond(description("Проверяет резервные копии."));

            var reply = prepare(fixture, 42, "HTTPS://ПРИМЕР.РФ/docs/Tool?edition=1#about").publish();
            assertThat(reply.text()).isEqualTo("Добавил инструмент в «Полезные ссылки».");
            assertThat(Files.readString(note)).contains("<" + base + "?edition=1#about>");
        }
    }

    @Test
    void doesNotWriteAnEntryThatWouldBeHiddenInsideAnUnfinishedMarkdownBlock() throws IOException {
        String unfinished = EXISTING + "\n```text\nкоманда\n";
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), unfinished);
        try (var fixture = new LinkOperationFixture(vault)) {
            fixture.expectSource(LANDING).andRespond(withSuccess("Archivist", MediaType.TEXT_PLAIN));
            fixture.expectCompletion().andRespond(description("Проверяет резервные копии."));
            var prepared = prepare(fixture, 42, LANDING);
            assertThatThrownBy(prepared::publish).isInstanceOf(IllegalStateException.class);
            assertThat(Files.readString(note)).isEqualTo(unfinished);
        }
    }

    private static TelegramOperation.PreparedResult prepare(LinkOperationFixture fixture, long updateId, String url) {
        var operation = fixture.operation(TelegramOperation.Command.SAVE_TOOL);
        assertThat(operation.command()).isEqualTo(TelegramOperation.Command.SAVE_TOOL);
        return operation.prepare().apply(new TelegramHandler.Request("owner", updateId), url);
    }
}
