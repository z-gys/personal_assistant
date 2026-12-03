package ru.zgys.personalassistant.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static ru.zgys.personalassistant.model.LinkOperationFixture.completion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestClient;

class MeetingImportTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MODEL_URL = "https://model.example.test/v1";
    private static final String FILENAME = "2026-11-27 09-30 Демо команды.md";
    private static final String TRANSCRIPT = """
            Обсудили стенд пилота.
            Анна: Я пришлю протокол завтра.
            """;
    private static final String SUMMARY = """
            {"topics":["Стенд пилота"],"agreements":[
              {"text":"Анна пришлёт протокол завтра.","evidence":"Анна: Я пришлю протокол завтра."}]}
            """;

    @TempDir
    Path temp;
    private Path vault;
    private Path raw;
    private Path meetings;
    private Path database;

    @BeforeEach
    void setUpVault() throws Exception {
        vault = temp.resolve("vault");
        raw = Files.createDirectories(vault.resolve("Работа/Встречи/raw"));
        meetings = raw.getParent();
        database = temp.resolve("assistant.sqlite3");
    }

    @Test
    void publishesRussianMeetingNotesAfterTwoMatchingScans() throws Exception {
        Path source = Files.writeString(raw.resolve(FILENAME), TRANSCRIPT);
        Path note = meetings.resolve(FILENAME);
        var calls = new AtomicInteger();
        try (var fixture = new Fixture()) {
            fixture.model.expect(requestTo(MODEL_URL + "/chat/completions")).andExpect(request -> {
                assertThat(transcriptFrom((MockClientHttpRequest) request)).isEqualTo(TRANSCRIPT);
                calls.incrementAndGet();
                assertThat(note).doesNotExist();
            }).andRespond(completion(SUMMARY));

            fixture.scan();
            assertThat(note).doesNotExist();
            assertThat(calls).hasValue(0);
            fixture.scan();

            assertThat(Files.readString(note)).contains("# Демо команды", "27.11.2026 в 09:30 МСК",
                    "## Темы\n\n- Стенд пилота", "## Договорённости\n\n- Анна пришлёт протокол завтра.");
            assertThat(Files.readString(source)).isEqualTo(TRANSCRIPT);
            assertStoredMeeting(1);
        }
    }

    @Test
    void acceptsOnlyDirectUtf8MarkdownWithAValidDateTimeAndTitle() throws Exception {
        for (String invalid : List.of("2026-02-30 09-30 Демо.md", "2026-11-27 24-00 Демо.md",
                "2026-11-27 Демо.md", "2026-11-27 09:30 Демо.md", "2026-11-27 09-30 .md",
                "2026-11-27 09-30 Демо.txt", "0000-11-27 09-30 Демо.md")) {
            Files.writeString(raw.resolve(invalid), TRANSCRIPT);
        }
        Path nested = Files.createDirectory(raw.resolve("подпапка"));
        Files.writeString(nested.resolve(FILENAME), TRANSCRIPT);
        Files.write(raw.resolve("2026-12-01 09-30 Ошибка UTF-8.md"), new byte[]{(byte) 0xff});
        Files.writeString(raw.resolve("2026-12-01 09-30 Пустой файл.md"), " \n");
        Path external = Files.writeString(temp.resolve("outside.md"), TRANSCRIPT);
        Files.createSymbolicLink(raw.resolve("2026-12-01 09-30 Ссылка.md"), external);
        Files.writeString(raw.resolve("2026-12-01 00-00   DQF - выпуск  .md"), "\uFEFFОбсудили выпуск.\r\n");
        Files.writeString(raw.resolve("2026-12-01 23-59 Итоги дня.md"), TRANSCRIPT);
        try (var fixture = new Fixture()) {
            fixture.model.expect(requestTo(MODEL_URL + "/chat/completions")).andExpect(request ->
                    assertThat(transcriptFrom((MockClientHttpRequest) request)).isEqualTo("Обсудили выпуск.\n"))
                    .andRespond(completion("{\"topics\":[\"Выпуск\"],\"agreements\":[]}"));
            fixture.expectSummary();
            fixture.scan();
            fixture.scan();
            fixture.scan();
        }
        assertThat(notes()).containsExactlyInAnyOrder(meetings.resolve("2026-12-01 00-00 DQF - выпуск.md"),
                meetings.resolve("2026-12-01 23-59 Итоги дня.md"));
        assertThat(Files.readString(meetings.resolve("2026-12-01 00-00 DQF - выпуск.md")))
                .contains("# DQF - выпуск", "01.12.2026 в 00:00 МСК", "Договорённости не зафиксированы.");
    }

    @Test
    void waitsForTheLatestBytesEvenWhenSizeAndModificationTimeMatch() throws Exception {
        Path source = Files.writeString(raw.resolve(FILENAME), TRANSCRIPT.replace("пилота", "релиза"));
        var originalTime = Files.getLastModifiedTime(source);
        try (var fixture = new Fixture()) {
            fixture.model.expect(requestTo(MODEL_URL + "/chat/completions")).andExpect(request ->
                    assertThat(transcriptFrom((MockClientHttpRequest) request)).isEqualTo(TRANSCRIPT))
                    .andRespond(completion(SUMMARY));
            fixture.scan();
            Files.writeString(source, TRANSCRIPT);
            Files.setLastModifiedTime(source, originalTime);
            fixture.scan();
            assertThat(notes()).isEmpty();
            fixture.scan();
            assertThat(notes()).containsExactly(meetings.resolve(FILENAME));
        }
    }

    @Test
    void discardsExtractionIfTheTranscriptChangesDuringTheModelCall() throws Exception {
        Path source = Files.writeString(raw.resolve(FILENAME), TRANSCRIPT.replace("пилота", "релиза"));
        try (var fixture = new Fixture()) {
            fixture.model.expect(requestTo(MODEL_URL + "/chat/completions")).andRespond(request -> {
                Files.writeString(source, TRANSCRIPT);
                return completion(SUMMARY.replace("Стенд пилота", "Стенд релиза")).createResponse(request);
            });
            fixture.expectSummary();
            fixture.scan();
            fixture.scan();
            assertThat(notes()).isEmpty();
            fixture.scan();
            fixture.scan();
            assertThat(Files.readString(meetings.resolve(FILENAME))).contains("Стенд пилота")
                    .doesNotContain("Стенд релиза");
        }
    }

    @Test
    void retriesAnAgreementWithUnverifiableEvidenceWithoutPublishingIt() throws Exception {
        Files.writeString(raw.resolve(FILENAME), TRANSCRIPT);
        try (var fixture = new Fixture()) {
            fixture.model.expect(requestTo(MODEL_URL + "/chat/completions")).andRespond(
                    completion(SUMMARY.replace("Анна: Я пришлю протокол завтра.", "Анна: Я отправлю отчёт.")));
            fixture.expectSummary();
            fixture.scan();
            fixture.scan();
            assertThat(notes()).isEmpty();
            fixture.scan();
            assertStoredMeeting(1);
        }
    }

    @Test
    void retriesAnEnglishExtractionWithoutPublishingIt() throws Exception {
        Files.writeString(raw.resolve(FILENAME), TRANSCRIPT);
        try (var fixture = new Fixture()) {
            fixture.model.expect(requestTo(MODEL_URL + "/chat/completions")).andRespond(completion(
                    SUMMARY.replace("Стенд пилота", "Pilot environment")
                            .replace("Анна пришлёт протокол завтра.", "Anna will send the minutes tomorrow.")));
            fixture.expectSummary();
            fixture.scan();
            fixture.scan();
            assertThat(notes()).isEmpty();
            fixture.scan();
            assertStoredMeeting(1);
        }
    }

    @Test
    void resumesPreparedExtractionWhenTheDirectoryWasUnwritableAndTheSourceIsGone() throws Exception {
        Path source = Files.writeString(raw.resolve(FILENAME), TRANSCRIPT);
        assumeTrue(Files.getFileStore(meetings).supportsFileAttributeView(PosixFileAttributeView.class));
        var permissions = Files.getPosixFilePermissions(meetings);
        try (var fixture = new Fixture()) {
            Files.setPosixFilePermissions(meetings, PosixFilePermissions.fromString("r-x------"));
            assumeFalse(Files.isWritable(meetings));
            fixture.expectSummary();
            fixture.scan();
            fixture.scan();
            assertThat(notes()).isEmpty();
            assertStoredMeeting(0);
        } finally {
            Files.setPosixFilePermissions(meetings, permissions);
        }
        Files.delete(source);
        try (var restarted = new Fixture()) {
            restarted.scan();
            assertThat(Files.readString(meetings.resolve(FILENAME))).contains("Анна пришлёт протокол завтра.");
            assertStoredMeeting(1);
        }
    }

    @Test
    void recoversOnePublishedNoteAfterTheCompletionUpdateFailsAndTheTranscriptResyncs() throws Exception {
        Path source = Files.writeString(raw.resolve(FILENAME), TRANSCRIPT);
        Path manual = Files.writeString(meetings.resolve(FILENAME), "# Существующая заметка\n");
        Path published;
        String oldMarkdown;
        try (var fixture = new Fixture()) {
            executeSql("""
                    CREATE TRIGGER reject_publication BEFORE UPDATE ON meeting_imports
                    BEGIN SELECT RAISE(FAIL, 'test failure'); END
                    """);
            fixture.expectSummary();
            fixture.scan();
            fixture.scan();
            assertStoredMeeting(0);
            assertThat(Files.readString(manual)).isEqualTo("# Существующая заметка\n");
            assertThat(notes()).hasSize(2);
            published = notes().stream().filter(path -> !path.equals(manual)).findFirst().orElseThrow();
            oldMarkdown = Files.readString(published);
            assertThat(oldMarkdown).contains("Анна пришлёт протокол завтра.");
        }

        Files.delete(source);
        Files.delete(manual);
        Path archived = Files.move(published, Files.createDirectories(vault.resolve("Архив")).resolve("Протокол.md"));
        executeSql("DROP TRIGGER reject_publication");
        try (var restarted = new Fixture()) {
            restarted.scan();
            assertStoredMeeting(1);
            Files.writeString(source, TRANSCRIPT);
            restarted.scan();
            restarted.scan();
            assertThat(notes()).isEmpty();
            assertThat(Files.readString(archived)).isEqualTo(oldMarkdown);
        }
    }

    private List<Path> notes() throws Exception {
        try (var paths = Files.list(meetings)) {
            return paths.filter(Files::isRegularFile).toList();
        }
    }

    private void executeSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString());
                var statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private void assertStoredMeeting(int published) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString());
                var statement = connection.createStatement();
                var result = statement.executeQuery("""
                        SELECT owner_id, meeting_key, starts_at_moscow, extraction, published FROM meeting_imports
                        """)) {
            assertThat(result.next()).isTrue();
            assertThat(result.getString("owner_id")).isEqualTo("meeting-owner");
            assertThat(result.getString("meeting_key")).isEqualTo("2026-11-27T09:30 Демо команды");
            assertThat(result.getString("starts_at_moscow")).isEqualTo("2026-11-27T09:30");
            assertThat(JSON.readTree(result.getString("extraction")).at("/agreements/0/evidence").asText())
                    .isEqualTo("Анна: Я пришлю протокол завтра.");
            assertThat(result.getInt("published")).isEqualTo(published);
            assertThat(result.next()).isFalse();
        }
    }

    private static String transcriptFrom(MockClientHttpRequest request) throws IOException {
        var body = JSON.readTree(request.getBodyAsBytes());
        return JSON.readTree(body.at("/messages/1/content").asText()).path("transcript").asText();
    }

    private class Fixture implements AutoCloseable {
        final MockRestServiceServer model;
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();

        Fixture() {
            RestClient.Builder client = RestClient.builder();
            model = MockRestServiceServer.bindTo(client).build();
            var api = OpenAiApi.builder().baseUrl(MODEL_URL).apiKey("synthetic-key")
                    .completionsPath("/chat/completions").restClientBuilder(client)
                    .responseErrorHandler(new DefaultResponseErrorHandler()).build();
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("meeting-test", Map.of(
                    "assistant.obsidian.path", vault.toString(), "assistant.sqlite.path", database.toString(),
                    "OWNER_ID", "meeting-owner")));
            context.scan("ru.zgys.personalassistant.meetings", "ru.zgys.personalassistant.obsidian");
            context.registerBean(ObjectMapper.class, () -> JSON);
            context.registerBean(LanguageModel.class, () -> new LanguageModel(Optional.of(api), JSON));
            context.refresh();
        }

        void scan() {
            context.getBean("meetingImport", Runnable.class).run();
        }

        void expectSummary() {
            model.expect(requestTo(MODEL_URL + "/chat/completions")).andRespond(completion(SUMMARY));
        }

        @Override
        public void close() {
            context.close();
            model.verify();
        }
    }
}
