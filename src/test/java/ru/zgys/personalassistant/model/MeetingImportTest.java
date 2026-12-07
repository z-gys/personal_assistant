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
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import ru.zgys.personalassistant.tasks.TaskStore;

class MeetingImportTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MODEL_URL = "https://model.example.test/v1";
    private static final String FILENAME = "2026-11-27 09-30 Демо команды.md";
    private static final Instant IMPORTED_AT = Instant.parse("2026-11-30T08:15:00Z");
    private static final String OWNER_NAME = "Алексей Морозов";
    private static final String EXPLICIT_ACTION = "Алексей Морозов подготовит демо до четверга.";
    private static final String ANOTHER_ACTION = "Алексей Морозов сверит журнал.";
    private static final Candidate DEMO = new Candidate("подготовит демо до четверга.", OWNER_NAME,
            "assignment", EXPLICIT_ACTION);
    private static final Candidate REVIEW = new Candidate("сверит журнал.", OWNER_NAME, "assignment", ANOTHER_ACTION);
    private static final String TRANSCRIPT = """
            Обсудили стенд пилота.
            Анна: Я пришлю протокол завтра.
            """;
    private static final String SUMMARY = """
            {"topics":["Стенд пилота"],"agreements":[
              {"text":"Анна пришлёт протокол завтра.","evidence":"Анна: Я пришлю протокол завтра."}],
             "ambiguous_names":[],"owner_actions":[]}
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
    void createsATaskForAnExplicitlyAssignedActionInTheOwnersTaskList() throws Exception {
        Files.writeString(raw.resolve(FILENAME), TRANSCRIPT + EXPLICIT_ACTION + "\n");
        var summary = summaryWithActions(List.of(DEMO), List.of());
        summary.withArray("agreements").addObject().put("text", EXPLICIT_ACTION).put("evidence", EXPLICIT_ACTION);
        try (var fixture = new Fixture(OWNER_NAME, "Лёша")) {
            fixture.model.expect(requestTo(MODEL_URL + "/chat/completions")).andExpect(request -> {
                var input = modelInput((MockClientHttpRequest) request);
                assertThat(input.path("owner_names")).isEqualTo(JSON.readTree("[\"Алексей Морозов\",\"Лёша\"]"));
            }).andRespond(completion(summary.toString()));

            fixture.scan();
            fixture.scan();
            assertThat(Files.readString(meetings.resolve(FILENAME))).contains(EXPLICIT_ACTION);
            assertThat(taskTexts()).containsExactly(DEMO.task());
        }
    }

    @Test
    void validatesCroppedAssignmentsAndConflictingSpeakerBindingsAgainstTheWholeMeeting() throws Exception {
        String fragment = OWNER_NAME + " подготовит отчёт.";
        String binding = "Спикер 1: Алексей Морозов.";
        String uncertain = "Спикер 1: Я сверю отчёт.";
        String promise = OWNER_NAME + ": Хорошо, я отправлю протокол.";
        String second = "Спикер 2: Я соберу протокол.";
        String explicit = "Спикер 2 — это Алексей Морозов.";
        Files.writeString(raw.resolve(FILENAME), TRANSCRIPT + String.join("\n", "Анна или " + fragment, binding,
                "Если Алексей Морозов подготовит отчёт, покажем заказчику.", "Спикер 1 — Анна.", uncertain,
                promise, explicit, second, "Обсудили CI/CD."));
        var result = summaryWithActions(List.of(
                new Candidate("подготовит отчёт.", OWNER_NAME, "assignment", fragment),
                new Candidate("подготовит отчёт", OWNER_NAME, "assignment", OWNER_NAME + " подготовит отчёт"),
                new Candidate("Я сверю отчёт.", OWNER_NAME, "promise", uncertain, binding, ""),
                new Candidate("Я соберу протокол.", OWNER_NAME, "promise", second, explicit, ""),
                new Candidate("я отправлю протокол.", OWNER_NAME, "promise", promise)), List.of());
        result.withArray("topics").add("CI/CD");
        try (var fixture = new Fixture(OWNER_NAME, "")) {
            fixture.expect(result);
            fixture.scan();
            fixture.scan();
            assertThat(taskTexts()).containsExactlyInAnyOrder("я отправлю протокол.", "Я соберу протокол.");
            assertThat(Files.readString(meetings.resolve(FILENAME))).contains("- CI/CD", "Анна пришлёт протокол завтра.");
        }
    }

    @Test
    void splitsLongMeetingsAndPublishesTheLastAgreementOnlyOnce() throws Exception {
        String filler = "Обсудили расписание. ".repeat(18) + "\n";
        String last = "Анна: Я пришлю протокол завтра.";
        Files.writeString(raw.resolve(FILENAME), filler.repeat(24) + last);
        var calls = new AtomicInteger();
        try (var fixture = new Fixture()) {
            fixture.model.expect(requestTo(MODEL_URL + "/chat/completions"))
                    .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                            .withStatus(org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE));
            fixture.model.expect(org.springframework.test.web.client.ExpectedCount.manyTimes(),
                    requestTo(MODEL_URL + "/chat/completions")).andRespond(request -> {
                String chunk = transcriptFrom((MockClientHttpRequest) request);
                assertThat(chunk.length()).isLessThanOrEqualTo(3000);
                calls.incrementAndGet();
                ObjectNode value = (ObjectNode) JSON.readTree(SUMMARY);
                if (!chunk.contains(last)) {
                    value.withArray("agreements").removeAll();
                }
                return completion(value.toString()).createResponse(request);
            });
            fixture.scan();
            fixture.scan();
            fixture.scan();
            assertThat(calls.get()).isGreaterThan(1);
            assertThat(Files.readString(meetings.resolve(FILENAME))).containsOnlyOnce("Анна пришлёт протокол завтра.");
        }
    }

    @Test
    void defersTransientFailureOfTheSameVersionAndPicksUpAnEditedFile() throws Exception {
        Path file = Files.writeString(raw.resolve(FILENAME), TRANSCRIPT);
        try (var fixture = new Fixture()) {
            fixture.model.expect(requestTo(MODEL_URL + "/chat/completions"))
                    .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withServiceUnavailable());
            fixture.expectSummary();
            fixture.scan();
            fixture.scan();
            fixture.scan();
            fixture.scan();
            assertThat(notes()).isEmpty();
            Files.writeString(file, TRANSCRIPT + "\nНовая версия.");
            fixture.scan();
            fixture.scan();
            assertStoredMeeting(1);
        }
    }

    @Test
    void acceptsWholeOwnerNamesAndLinkedSpeakersAndLeavesUnclearActionsInTheNote() throws Exception {
        String group = "Анна и ЛЁША соберут вопросы.";
        String promise = "АЛЕКСЕЙ   МОРОЗОВ: Я отправлю протокол.";
        String inline = "Спикер 2 (Алексей Морозов): Я обновлю страницу.";
        String binding = "Спикер 3 — Алексей Морозов.";
        String linked = "Спикер 3: Я сверю выписку.";
        String recipient = "Анна подготовит демо для Лёши.";
        String other = "Алексей Петров подготовит стенд.";
        String unknown = "Спикер 4: Я соберу ответы.";
        String shortName = "Алексей запишет видео.";
        String alternate = "Алексей Морозов или Анна подготовит доклад.";
        String declined = "Алексей Морозов не подготовит доклад.";
        String delegated = "Подготовить сводку поручили Алексею Морозову.";
        String proposal = "Может, Алексей Морозов проведёт демонстрацию?";
        String ambiguous = "Саша подготовит план.";
        String ambiguousFromModel = "Алёша обновит таблицу.";
        String unidentified = "Договорились сверить логи, исполнителя выберем завтра.";
        String borrowed = "Алексей Морозов: Анна, пришли отчёт.";
        String negativeBinding = "Спикер 7 — не Алексей Морозов.";
        String fakeBinding = "Спикер 8 подготовит отчёт для Алексея Морозова.";
        String speakerSeven = "Спикер 7: Я подготовлю отчёт.";
        String speakerEight = "Спикер 8: Я перепроверю отчёт.";
        String separateActions = "Алексей Морозов подготовит стенд. Анна обновит список.";
        Files.writeString(raw.resolve(FILENAME), TRANSCRIPT + String.join("\n", group, promise, inline, binding,
                linked, recipient, other, unknown, shortName, alternate, declined, delegated, proposal, ambiguous,
                ambiguousFromModel, unidentified,
                borrowed, negativeBinding, fakeBinding, speakerSeven, speakerEight, separateActions,
                "Спикер 5 (Саша): Здесь Александр Смирнов.", "Спикер 6 (Саша): Здесь Александра Волкова."));
        var candidates = List.of(
                new Candidate("соберут вопросы.", "лёша", "assignment", group, "", "Анна и ЛЁША"),
                new Candidate("Я отправлю протокол.", OWNER_NAME, "promise", promise),
                new Candidate("Я обновлю страницу.", OWNER_NAME, "promise", inline),
                new Candidate("Я сверю выписку.", OWNER_NAME, "promise", linked, binding, ""),
                new Candidate("Подготовить сводку", "Алексею Морозову", "assignment", delegated),
                new Candidate("соберут вопросы.", "Лёша", "assignment", group, "", "Анна и ЛЁША"),
                new Candidate("подготовит демо", "Лёши", "assignment", recipient),
                new Candidate("подготовит стенд.", "Алексей Петров", "assignment", other),
                new Candidate("подготовит стенд.", "Алексей", "assignment", other),
                new Candidate("Я соберу ответы.", OWNER_NAME, "promise", unknown),
                new Candidate("запишет видео.", "Алёша", "assignment", shortName, "", "Алексей"),
                new Candidate("подготовит доклад.", OWNER_NAME, "assignment", alternate, "", OWNER_NAME + " или Анна"),
                new Candidate("не подготовит доклад.", OWNER_NAME, "assignment", declined),
                new Candidate("проведёт демонстрацию", OWNER_NAME, "assignment", OWNER_NAME + " проведёт демонстрацию"),
                new Candidate("подготовит план.", "Саша", "assignment", ambiguous),
                new Candidate("обновит таблицу.", "Алёша", "assignment", ambiguousFromModel),
                new Candidate("сверить логи", OWNER_NAME, "assignment", unidentified),
                new Candidate("выгрузит метрики.", OWNER_NAME, "assignment", OWNER_NAME + " выгрузит метрики."),
                new Candidate("выгрузит метрики.", OWNER_NAME, "assignment", OWNER_NAME),
                new Candidate("пришли отчёт.", OWNER_NAME, "promise", borrowed),
                new Candidate("Я подготовлю отчёт.", OWNER_NAME, "promise", speakerSeven, negativeBinding, ""),
                new Candidate("Я перепроверю отчёт.", OWNER_NAME, "promise", speakerEight, fakeBinding, ""),
                new Candidate("обновит список.", OWNER_NAME, "assignment", separateActions));
        var result = summaryWithActions(candidates, List.of("АЛЁША"));
        result.withArray("agreements").addObject().put("text", unidentified).put("evidence", unidentified);
        try (var fixture = new Fixture(OWNER_NAME, "Лёша, Лёши, Саша, Алексей, Алёша, Алексею Морозову")) {
            fixture.expect(result);
            fixture.scan();
            fixture.scan();
            assertThat(taskTexts()).containsExactly("соберут вопросы.", "Я отправлю протокол.",
                    "Я обновлю страницу.", "Я сверю выписку.", "Подготовить сводку");
            assertThat(Files.readString(meetings.resolve(FILENAME))).contains(unidentified);
        }
    }

    @Test
    void retriesTheEntireBatchAfterANoteWasPublishedAndOneTaskCouldNotBeInserted() throws Exception {
        Path source = Files.writeString(raw.resolve(FILENAME), TRANSCRIPT + EXPLICIT_ACTION + "\n" + ANOTHER_ACTION);
        Path note = meetings.resolve(FILENAME);
        String markdown;
        try (var fixture = new Fixture(OWNER_NAME, "")) {
            executeSql("""
                    CREATE TRIGGER reject_one_task BEFORE INSERT ON tasks WHEN NEW.meeting_action_index = 1
                    BEGIN SELECT RAISE(FAIL, 'test failure'); END
                    """);
            fixture.expect(summaryWithActions(List.of(DEMO, REVIEW), List.of()));
            fixture.scan();
            fixture.scan();
            assertThat(taskTexts()).isEmpty();
            assertStoredMeeting(0);
            markdown = Files.readString(note);
        }
        Files.delete(source);
        executeSql("DROP TRIGGER reject_one_task");
        try (var restarted = new Fixture(OWNER_NAME, "")) {
            restarted.scan();
            assertThat(taskTexts()).containsExactly(DEMO.task(), REVIEW.task());
            assertThat(Files.readString(note)).isEqualTo(markdown);
            assertStoredMeeting(1);
        }
    }

    @Test
    void keepsTaskIdsAndCompletionWhenImportRetriesAfterTasksWereCommitted() throws Exception {
        Path source = Files.writeString(raw.resolve(FILENAME), TRANSCRIPT + EXPLICIT_ACTION + "\n" + ANOTHER_ACTION);
        try (var fixture = new Fixture(OWNER_NAME, "")) {
            executeSql("""
                    CREATE TRIGGER reject_import_completion BEFORE UPDATE ON meeting_imports
                    BEGIN SELECT RAISE(FAIL, 'test failure'); END
                    """);
            fixture.expect(summaryWithActions(List.of(DEMO, REVIEW), List.of()));
            fixture.scan();
            fixture.scan();
            assertThat(taskTexts()).containsExactly(DEMO.task(), REVIEW.task());
            assertStoredMeeting(0);
        }
        var before = taskStates();
        executeSql("""
                UPDATE tasks SET completed_at_ms = 1796100000000, completed_telegram_update_id = 84
                WHERE id = %d
                """.formatted(before.getFirst().id()));
        var completed = taskStates();
        Files.delete(source);
        executeSql("DROP TRIGGER reject_import_completion");
        try (var restarted = new Fixture(OWNER_NAME, "", IMPORTED_AT.plusSeconds(60))) {
            restarted.scan();
            Files.writeString(source, TRANSCRIPT + EXPLICIT_ACTION + "\n" + ANOTHER_ACTION);
            restarted.scan();
            restarted.scan();
            assertThat(taskStates()).isEqualTo(completed);
            assertThat(notes()).containsExactly(meetings.resolve(FILENAME));
            assertStoredMeeting(1);
        }
    }

    @Test
    void finishesASession25ImportWithTheOriginalSummaryAndWithoutInventingTasks() throws Exception {
        try (var fixture = new Fixture(OWNER_NAME, "")) {
            executeSql("""
                    INSERT INTO meeting_imports (owner_id, meeting_key, import_id, title, starts_at_moscow, extraction)
                    VALUES ('meeting-owner', '2026-11-27T09:30 Демо команды',
                            'c051250a-0d88-4de5-8e92-a28c9e33cdd1', 'Демо команды', '2026-11-27T09:30',
                            '{"topics":["Стенд пилота"],"agreements":[
                               {"text":"Анна пришлёт протокол завтра.","evidence":"Анна: Я пришлю протокол завтра."}]}')
                    """);
            fixture.scan();
            assertThat(taskTexts()).isEmpty();
            assertThat(Files.readString(meetings.resolve(FILENAME))).contains("Анна пришлёт протокол завтра.");
            assertStoredMeeting(1);
        }
    }

    private static ObjectNode summaryWithActions(List<Candidate> candidates,
            List<String> ambiguousNames) throws IOException {
        var summary = (ObjectNode) JSON.readTree(SUMMARY);
        var ambiguous = summary.withArray("ambiguous_names");
        ambiguousNames.forEach(ambiguous::add);
        var actions = summary.withArray("owner_actions");
        for (Candidate candidate : candidates) {
            actions.addObject().put("task", candidate.task()).put("assignee", candidate.assignee())
                    .put("kind", candidate.kind()).put("evidence", candidate.evidence())
                    .put("speaker_binding", candidate.speakerBinding()).put("assignee_phrase", candidate.assigneePhrase());
        }
        return summary;
    }

    private List<String> taskTexts() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString());
                var statement = connection.createStatement();
                var result = statement.executeQuery("""
                        SELECT text FROM tasks WHERE owner_id = 'meeting-owner' AND source = 'meeting' ORDER BY id
                        """)) {
            var texts = new ArrayList<String>();
            while (result.next()) {
                texts.add(result.getString("text"));
            }
            return texts;
        }
    }

    private List<TaskState> taskStates() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString());
                var statement = connection.createStatement();
                var result = statement.executeQuery("""
                        SELECT id, text, created_at_ms, completed_at_ms, completed_telegram_update_id
                        FROM tasks ORDER BY id
                        """)) {
            var tasks = new ArrayList<TaskState>();
            while (result.next()) {
                tasks.add(new TaskState(result.getLong("id"), result.getString("text"),
                        result.getLong("created_at_ms"), result.getLong("completed_at_ms"),
                        result.getLong("completed_telegram_update_id")));
            }
            return tasks;
        }
    }

    private record TaskState(long id, String text, long createdAt, long completedAt, long completingUpdate) {}

    private record Candidate(String task, String assignee, String kind, String evidence, String speakerBinding,
            String assigneePhrase) {
        private Candidate(String task, String assignee, String kind, String evidence) {
            this(task, assignee, kind, evidence, "", "assignment".equals(kind) ? assignee : "");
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
                    .andRespond(completion("""
                            {"topics":["Выпуск"],"agreements":[],"ambiguous_names":[],"owner_actions":[]}
                            """));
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
        return modelInput(request).path("transcript").asText();
    }

    private static JsonNode modelInput(MockClientHttpRequest request) throws IOException {
        var body = JSON.readTree(request.getBodyAsBytes());
        return JSON.readTree(body.at("/messages/1/content").asText());
    }

    private class Fixture implements AutoCloseable {
        final MockRestServiceServer model;
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();

        Fixture() {
            this("", "");
        }

        Fixture(String ownerName, String aliases) {
            this(ownerName, aliases, IMPORTED_AT);
        }

        Fixture(String ownerName, String aliases, Instant time) {
            RestClient.Builder client = RestClient.builder();
            model = MockRestServiceServer.bindTo(client).build();
            var api = OpenAiApi.builder().baseUrl(MODEL_URL).apiKey("synthetic-key")
                    .completionsPath("/chat/completions").restClientBuilder(client)
                    .responseErrorHandler(new DefaultResponseErrorHandler()).build();
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("meeting-test", Map.of(
                    "assistant.obsidian.path", vault.toString(), "assistant.sqlite.path", database.toString(),
                    "assistant.meetings.owner-name", ownerName, "assistant.meetings.owner-aliases", aliases,
                    "OWNER_ID", "meeting-owner")));
            context.scan("ru.zgys.personalassistant.meetings", "ru.zgys.personalassistant.obsidian");
            context.register(TaskStore.class);
            context.registerBean(InstantSource.class, () -> InstantSource.fixed(time));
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

        void expect(JsonNode summary) {
            model.expect(requestTo(MODEL_URL + "/chat/completions")).andRespond(completion(summary.toString()));
        }

        @Override
        public void close() {
            context.close();
            model.verify();
        }
    }
}
