package ru.zgys.personalassistant.telegram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.tasks.TaskReminders;
import ru.zgys.personalassistant.tasks.TaskStore;

class AddTaskCommandTest {
    private static final TelegramOwner OWNER = new TelegramOwner("workspace-owner", 101, 202);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MISSING_TEXT = "Напишите текст задачи после /add_task.";
    private static final String INVALID_DUE =
            "Проверьте дедлайн. Например, --due 2026-12-01 или --due 2026-12-01 14:30 (МСК).";
    private static final ResponseCreator SENT = withSuccess("{\"ok\":true,\"result\":{}}", MediaType.APPLICATION_JSON);

    @TempDir
    Path tempDirectory;

    @Test
    void reportsAnIncompleteSummaryAfterAnUnconfirmedPage() {
        try (var bot = new Fixture(database())) {
            bot.server.expect(requestTo("https://telegram.test/sendMessage")).andRespond(withServerError());
            bot.expectReply("Не удалось доставить бриф полностью. Повторите /summary позже.", null, SENT);
            bot.requestSummary(1, "");
        }
    }

    @Test
    void queuesTheEntireSummarySnapshotBeforeReturningToPolling() {
        var queue = new ArrayDeque<Runnable>();
        try (var bot = new Fixture(database(), queue::add)) {
            bot.addMeetingTasks(OWNER.id(), List.of("Старая задача"));
            bot.requestSummary(1, "");
            bot.addMeetingTasks(OWNER.id(), List.of("Новая задача"));
            assertThat(queue).hasSize(1);
            bot.server.expect(requestTo("https://telegram.test/sendMessage")).andExpect(request -> {
                String text = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes()).path("text").asText();
                assertThat(text).contains("Старая задача").doesNotContain("Новая задача");
            }).andRespond(SENT);
            queue.remove().run();
        }
    }

    @Test
    void doesNotSendAnUnsolicitedReminderUntilTheConfiguredPairHasBeenVerified() throws Exception {
        Instant deadline = Instant.parse("2026-12-01T11:30:00Z");
        try (var bot = new Fixture(database())) {
            bot.now.set(deadline);
            bot.expectReply("Добавил задачу „Демо“. Дедлайн — 01.12.2026 в 14:30 МСК.", null, SENT);
            bot.handler.handle().accept(new TelegramHandler.Request(OWNER.id(), 1), "Демо --due 2026-12-01 14:30");
            bot.runReminders();
            assertThat(firstReminder(1)).isNull();
            bot.context.getBean(OwnerChatBinding.class).confirm();
        }
        try (var bot = new Fixture(database())) {
            bot.now.set(deadline);
            bot.expectReply("Наступил срок задачи №1.\nДемо", "complete_task:1", SENT);
            bot.runReminders();
            assertThat(firstReminder(1)).isEqualTo(deadline);
        }
        assertThat(new OwnerChatBinding(database().toString(), new TelegramOwner(OWNER.id(), 101, 303)).verified())
                .isFalse();
    }

    @Test
    void sendsASeparateReminderWhenTheExplicitDeadlineArrives() {
        Instant deadline = Instant.parse("2026-12-01T11:30:00Z");
        try (var bot = new Fixture(database())) {
            bot.now.set(deadline.minusMillis(1));
            bot.send(41, "Подготовить демо --due 2026-12-01 14:30",
                    "Добавил задачу „Подготовить демо“. Дедлайн — 01.12.2026 в 14:30 МСК.");
            bot.runReminders();

            bot.now.set(deadline);
            bot.expectReply("Наступил срок задачи №1.\nПодготовить демо", "complete_task:1", SENT);
            bot.runReminders();
        }
    }

    @Test
    void dateOnlyRemindsAtSixMoscowTimeAndKeepsTheFirstTimestampAfterRestart() throws SQLException {
        Instant deadline = Instant.parse("2026-12-01T15:00:00Z");
        try (var bot = new Fixture(database())) {
            bot.now.set(deadline.minusSeconds(60));
            bot.send(41, "Открытая задача --due 2026-12-01",
                    "Добавил задачу „Открытая задача“. Дедлайн — 01.12.2026 в 18:00 МСК.");
            bot.send(42, "Закрытая задача --due 2026-12-01",
                    "Добавил задачу „Закрытая задача“. Дедлайн — 01.12.2026 в 18:00 МСК.");
            bot.send(43, "Задача без срока", "Добавил задачу „Задача без срока“.");
            bot.complete(44, 2);

            bot.now.set(deadline.minusMillis(1));
            bot.runReminders();
            assertThat(firstReminder(1)).isNull();

            bot.now.set(deadline);
            bot.expectReply("Наступил срок задачи №1.\nОткрытая задача", "complete_task:1", SENT);
            bot.runReminders();
            bot.now.set(deadline.plusSeconds(1));
            bot.runReminders();
        }

        try (var restarted = new Fixture(database())) {
            restarted.now.set(deadline.plusSeconds(2));
            restarted.runReminders();
        }
        assertThat(firstReminder(1)).isEqualTo(deadline);
        assertThat(firstReminder(2)).isNull();
        assertThat(firstReminder(3)).isNull();
    }

    @Test
    void pausesAllDueRemindersUntilRetryAfterAndChecksTheirStatusAgain() throws Exception {
        Instant deadline = Instant.parse("2026-12-01T11:30:00Z");
        var nanos = new AtomicLong();
        try (var bot = new Fixture(database(), Runnable::run, nanos::get)) {
            bot.now.set(deadline);
            for (int i = 1; i <= 2; i++) {
                bot.send(i, "Демо " + i + " --due 2026-12-01 14:30",
                        "Добавил задачу „Демо " + i + "“. Дедлайн — 01.12.2026 в 14:30 МСК.");
            }
            bot.expectReply("Наступил срок задачи №1.\nДемо 1", "complete_task:1",
                    withStatus(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_JSON)
                            .body("{\"parameters\":{\"retry_after\":10}}"));
            bot.runReminders();
            bot.server.verify();
            bot.server.reset();
            nanos.set(Duration.ofSeconds(9).toNanos());
            bot.runReminders();
            assertThat(firstReminder(1)).isNull();
            bot.complete(3, 1);
            nanos.set(Duration.ofSeconds(10).toNanos());
            bot.expectReply("Наступил срок задачи №2.\nДемо 2", "complete_task:2", SENT);
            bot.runReminders();
            assertThat(firstReminder(1)).isNull();
            assertThat(firstReminder(2)).isEqualTo(deadline);
        }
    }

    @Test
    void retriesDeliveryAfterTelegramRejectsTheReminder() throws SQLException {
        Instant deadline = Instant.parse("2026-12-01T11:30:00Z");
        try (var bot = new Fixture(database())) {
            bot.now.set(deadline.minusSeconds(60));
            bot.send(41, "Подготовить демо --due 2026-12-01 14:30",
                    "Добавил задачу „Подготовить демо“. Дедлайн — 01.12.2026 в 14:30 МСК.");

            bot.now.set(deadline);
            bot.expectReply("Наступил срок задачи №1.\nПодготовить демо", "complete_task:1", withServerError());
            bot.runReminders();
            assertThat(firstReminder(1)).isNull();
            bot.server.verify();
            bot.server.reset();

            Instant retryTime = deadline.plusSeconds(1);
            bot.now.set(retryTime);
            bot.expectReply("Наступил срок задачи №1.\nПодготовить демо", "complete_task:1", SENT);
            bot.runReminders();
            assertThat(firstReminder(1)).isEqualTo(retryTime);
        }
    }

    @Test
    void retriesWritingTheConfirmationWithoutResendingTheReminder() throws SQLException {
        Instant deadline = Instant.parse("2026-12-01T11:30:00Z");
        try (var bot = new Fixture(database())) {
            bot.now.set(deadline.minusSeconds(60));
            bot.send(41, "Подготовить демо --due 2026-12-01 14:30",
                    "Добавил задачу „Подготовить демо“. Дедлайн — 01.12.2026 в 14:30 МСК.");
            executeSql("""
                    CREATE TRIGGER fail_confirmation BEFORE UPDATE OF first_reminded_at_ms ON tasks
                    BEGIN SELECT RAISE(ABORT, 'test write failure'); END
                    """);

            bot.now.set(deadline);
            bot.expectReply("Наступил срок задачи №1.\nПодготовить демо", "complete_task:1", SENT);
            assertThatThrownBy(bot::runReminders).isInstanceOf(IllegalStateException.class);
            assertThat(firstReminder(1)).isNull();

            executeSql("DROP TRIGGER fail_confirmation");
            bot.now.set(deadline.plusSeconds(1));
            bot.runReminders();
            assertThat(firstReminder(1)).isEqualTo(deadline);
        }
    }

    @Test
    void savesTaskTextAndConvertsMoscowDeadlinesToInstants() throws SQLException {
        long before = System.currentTimeMillis();
        try (var bot = new Fixture(database())) {
            String text = "Сверить  план\nи параметр --due-date";
            bot.send(41, "  " + text + "  ", "Добавил задачу „" + text + "“.");
            bot.send(42, "Подготовить демо --due 2026-12-01",
                    "Добавил задачу „Подготовить демо“. Дедлайн — 01.12.2026 в 18:00 МСК.");
            bot.send(43, "Подготовить демо\u00A0--due\t2026-12-01 14:30",
                    "Добавил задачу „Подготовить демо“. Дедлайн — 01.12.2026 в 14:30 МСК.");
            bot.send(44, "Отправить отчёт --due 2028-02-29 00:00",
                    "Добавил задачу „Отправить отчёт“. Дедлайн — 29.02.2028 в 00:00 МСК.");
            bot.send(45, "Закончить отчёт --due 2028-02-29 23:59",
                    "Добавил задачу „Закончить отчёт“. Дедлайн — 29.02.2028 в 23:59 МСК.");
        }
        long after = System.currentTimeMillis();

        List<Row> rows = rows();
        assertThat(rows).extracting(Row::id).doesNotHaveDuplicates().allMatch(id -> id > 0);
        assertThat(rows).extracting(Row::updateId).containsExactly(41L, 42L, 43L, 44L, 45L);
        assertThat(rows).extracting(Row::text).containsExactly(
                "Сверить  план\nи параметр --due-date", "Подготовить демо", "Подготовить демо",
                "Отправить отчёт", "Закончить отчёт");
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.ownerId()).isEqualTo(OWNER.id());
            assertThat(row.source()).isEqualTo("telegram");
            assertThat(row.createdAtMs()).isBetween(before, after);
        });
        assertThat(rows).extracting(Row::dueAt).containsExactly(null,
                Instant.parse("2026-12-01T15:00:00Z"), Instant.parse("2026-12-01T11:30:00Z"),
                Instant.parse("2028-02-28T21:00:00Z"), Instant.parse("2028-02-29T20:59:00Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "--due 2026-12-01", "\u00A0--due 2026-12-01"})
    void rejectsMissingText(String argument) throws SQLException {
        try (var bot = new Fixture(database())) {
            bot.send(41, argument, MISSING_TEXT);
        }
        assertThat(rows()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "2026-02-30", "2026-12-01 24:00", "2026-12-01 09:60",
            "2026-12-01 --due 2026-12-02", "2026-2-01", "2026-12-01 9:30", "2026-12-01 09:30 МСК"})
    void rejectsInvalidDeadline(String value) throws SQLException {
        try (var bot = new Fixture(database())) {
            bot.send(41, "Подготовить демо --due " + value, INVALID_DUE);
        }
        assertThat(rows()).isEmpty();
    }

    @Test
    void savesFullTextWhenTheConfirmationWouldExceedTelegramsLimit() throws SQLException {
        String text = "а".repeat(4086);
        try (var bot = new Fixture(database())) {
            bot.send(41, text, "Добавил задачу.");
        }
        assertThat(rows()).extracting(Row::text).containsExactly(text);
    }

    @Test
    void retriesConfirmationAfterRestartWithoutChangingTheStoredTask() throws SQLException {
        String argument = "Подготовить демо --due 2026-12-01 14:30";
        String reply = "Добавил задачу „Подготовить демо“. Дедлайн — 01.12.2026 в 14:30 МСК.";
        try (var bot = new Fixture(database())) {
            bot.expectReply(reply, "complete_task:1", withServerError());
            assertThatThrownBy(() -> bot.handle(41, argument)).isInstanceOf(HttpServerErrorException.class);
        }
        List<Row> saved = rows();
        assertThat(saved).hasSize(1);

        try (var restarted = new Fixture(database())) {
            restarted.sendWithButton(41, argument, reply, "complete_task:1");
            assertThat(rows()).containsExactlyElementsOf(saved);
            restarted.sendWithButton(42, argument, reply, "complete_task:2");
        }
        assertThat(rows()).extracting(Row::updateId).containsExactly(41L, 42L);
    }

    @Test
    void showsTheMoscowDateAndRefreshesTheOpenTasksAfterClosingThem() throws SQLException {
        try (var bot = new Fixture(database())) {
            bot.now.set(Instant.parse("2026-12-01T21:15:00Z"));
            bot.send(41, "Подготовить демо --due 2026-12-01",
                    "Добавил задачу „Подготовить демо“. Дедлайн — 01.12.2026 в 18:00 МСК.");
            bot.addMeetingTasks(OWNER.id(), List.of("Сверить список\nи журнал"));
            bot.send(42, "Закрытая задача --due 2026-12-03",
                    "Добавил задачу „Закрытая задача“. Дедлайн — 03.12.2026 в 18:00 МСК.");
            bot.complete(43, 3);
            bot.addMeetingTasks("other-owner", List.of("Чужая задача"));
            var originalRows = rows();

            var first = bot.summary(44, "\u00A0", 1).getFirst();
            assertThat(first.path("text").asText()).isEqualTo("""
                    Бриф на 02.12.2026

                    Открытые задачи

                    №1 Подготовить демо
                    Дедлайн — 01.12.2026 в 18:00 МСК (просрочено).

                    №2 Сверить список
                    и журнал""");
            assertThat(buttons(first)).containsExactly("complete_task:1", "complete_task:2");
            assertThat(rows()).isEqualTo(originalRows);

            bot.complete(45, 1);
            var second = bot.summary(46, "", 1).getFirst();
            assertThat(second.path("text").asText()).isEqualTo("""
                    Бриф на 02.12.2026

                    Открытые задачи

                    №2 Сверить список
                    и журнал""");
            assertThat(buttons(second)).containsExactly("complete_task:2");

            bot.complete(47, 2);
            var empty = bot.summary(48, "", 1).getFirst();
            assertThat(empty.path("text").asText()).isEqualTo("Бриф на 02.12.2026\n\nОткрытых задач нет.");
            assertThat(empty.has("reply_markup")).isFalse();
        }
    }

    @Test
    void paginatesAllTasksAndKeepsLongTaskTextWithItsButton() {
        String header = "Бриф на 02.12.2026\n\nОткрытые задачи\n\n";
        String firstPart = header + "№12 ";
        String continuation = "Продолжение задачи №12\n\n";
        String longText = "а".repeat(TelegramApi.MAX_MESSAGE_LENGTH - firstPart.length() - 1) + "📌 конец";
        var tasks = new ArrayList<String>();
        for (int i = 1; i <= 11; i++) {
            tasks.add("Проверить задачу " + i);
        }
        tasks.add(longText);
        tasks.add("А".repeat(2500));
        tasks.add("Б".repeat(2500));
        try (var bot = new Fixture(database())) {
            bot.now.set(Instant.parse("2026-12-01T21:15:00Z"));
            bot.addMeetingTasks(OWNER.id(), tasks);
            var messages = bot.summary(41, "", 6);
            assertThat(messages).allSatisfy(message -> {
                assertThat(message.path("text").asText().length()).isLessThanOrEqualTo(TelegramApi.MAX_MESSAGE_LENGTH);
                assertThat(buttons(message)).hasSizeLessThanOrEqualTo(10);
            });
            var expectedActions = new ArrayList<String>();
            for (int i = 1; i <= tasks.size(); i++) {
                expectedActions.add("complete_task:" + i);
            }
            assertThat(messages.stream().flatMap(message -> buttons(message).stream()).toList())
                    .containsExactlyElementsOf(expectedActions);

            String start = messages.get(2).path("text").asText();
            String end = messages.get(3).path("text").asText();
            assertThat(start).startsWith(firstPart).endsWith("а");
            assertThat(end).startsWith(continuation + "📌");
            assertThat(start.substring(firstPart.length()) + end.substring(continuation.length())).isEqualTo(longText);
            assertThat(buttons(messages.get(3))).isEmpty();
        }
    }

    @Test
    void reportsUnavailableTasksSeparatelyFromAnEmptyBrief() throws SQLException {
        try (var bot = new Fixture(database())) {
            executeSql("DROP TABLE tasks");
            var message = bot.summary(41, "", 1).getFirst();
            assertThat(message.path("text").asText()).isEqualTo("Не удалось получить список задач. Попробуйте позже.");
            assertThat(message.has("reply_markup")).isFalse();
        }
    }

    @Test
    void retriesOnlyTheRateLimitedPageAndThenSendsTheRestOfTheBrief() {
        try (var bot = new Fixture(database())) {
            var tasks = new ArrayList<String>();
            for (int i = 1; i <= 21; i++) {
                tasks.add("Проверить задачу " + i);
            }
            bot.addMeetingTasks(OWNER.id(), tasks);
            var rejectedAt = new AtomicLong();
            bot.expectPage("complete_task:1", SENT);
            bot.expectPage("complete_task:11", request -> {
                rejectedAt.set(System.nanoTime());
                return withStatus(HttpStatus.TOO_MANY_REQUESTS).contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {"ok":false,"error_code":429,"parameters":{"retry_after":1}}
                                """).createResponse(request);
            });
            bot.expectPage("complete_task:11", request -> {
                assertThat(Duration.ofNanos(System.nanoTime() - rejectedAt.get())).isGreaterThanOrEqualTo(Duration.ofSeconds(1));
                return SENT.createResponse(request);
            });
            bot.expectPage("complete_task:21", SENT);

            bot.requestSummary(41, "");
            bot.server.verify(Duration.ofSeconds(5));
        }
    }

    private static List<String> buttons(JsonNode message) {
        var buttons = new ArrayList<String>();
        for (var row : message.at("/reply_markup/inline_keyboard")) {
            for (var button : row) {
                buttons.add(button.path("callback_data").asText());
            }
        }
        return buttons;
    }

    private Path database() {
        return tempDirectory.resolve("bot state #1").resolve("tasks.sqlite3");
    }

    private Instant firstReminder(long taskId) throws SQLException {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database().toUri().toASCIIString());
                var statement = connection.prepareStatement("SELECT first_reminded_at_ms FROM tasks WHERE id = ?")) {
            statement.setLong(1, taskId);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                long stamp = result.getLong(1);
                return result.wasNull() ? null : Instant.ofEpochMilli(stamp);
            }
        }
    }

    private void executeSql(String sql) throws SQLException {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database().toUri().toASCIIString());
                var statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private List<Row> rows() throws SQLException {
        assertThat(database()).isRegularFile();
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database().toUri().toASCIIString());
                var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT * FROM tasks ORDER BY id")) {
            List<Row> rows = new ArrayList<>();
            while (result.next()) {
                long dueAtMs = result.getLong("due_at_ms");
                Instant dueAt = result.wasNull() ? null : Instant.ofEpochMilli(dueAtMs);
                rows.add(new Row(result.getLong("id"), result.getString("owner_id"), result.getString("source"),
                        result.getString("text"), result.getLong("created_at_ms"), dueAt,
                        result.getLong("telegram_update_id")));
            }
            return rows;
        }
    }

    private record Row(long id, String ownerId, String source, String text, long createdAtMs, Instant dueAt,
            long updateId) {}

    private static class Fixture implements AutoCloseable {
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final MockRestServiceServer server;
        private final TelegramHandler handler;
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());

        Fixture(Path database) {
            this(database, Runnable::run);
        }

        Fixture(Path database, Executor worker) {
            this(database, worker, System::nanoTime);
        }

        Fixture(Path database, Executor worker, LongSupplier nanos) {
            RestClient.Builder client = RestClient.builder().baseUrl("https://telegram.test");
            server = MockRestServiceServer.bindTo(client).build();
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("testDatabase",
                    Map.of("assistant.sqlite.path", database.toString())));
            var timers = new TelegramConfiguration().telegramOperationTimers();
            context.registerBean("telegramOperationTimers", ScheduledThreadPoolExecutor.class, () -> timers);
            context.registerBean(TelegramApi.class, () -> new TelegramApi(client.build(), OWNER, JSON, nanos, timers));
            context.registerBean(TelegramOwner.class, () -> OWNER);
            context.register(OwnerChatBinding.class);
            context.registerBean(InstantSource.class, () -> now::get);
            context.registerBean("telegramOperationWorkers", Executor.class, () -> worker);
            context.scan("ru.zgys.personalassistant.tasks", "ru.zgys.personalassistant.brief");
            context.refresh();
            handler = context.getBean("addTaskHandler", TelegramHandler.class);
        }

        void send(long updateId, String argument, String reply) {
            sendWithButton(updateId, argument, reply, null);
        }

        void sendWithButton(long updateId, String argument, String reply, String callbackData) {
            expectReply(reply, callbackData, SENT);
            handle(updateId, argument);
            server.verify();
            server.reset();
        }

        void expectReply(String reply, String callbackData, ResponseCreator response) {
            var expectation = server.expect(requestTo("https://telegram.test/sendMessage"))
                    .andExpect(jsonPath("$.chat_id").value(202))
                    .andExpect(jsonPath("$.text").value(reply));
            if (callbackData != null) {
                expectation.andExpect(jsonPath("$.reply_markup.inline_keyboard[0][0].callback_data")
                        .value(callbackData));
            }
            expectation.andRespond(response);
        }

        void handle(long updateId, String argument) {
            context.getBean(OwnerChatBinding.class).confirm();
            handler.handle().accept(new TelegramHandler.Request(OWNER.id(), updateId), argument);
        }

        void runReminders() {
            context.getBean(TaskReminders.class).sendDueReminders();
        }

        void complete(long updateId, long taskId) {
            expectReply("Задача выполнена.", null, SENT);
            context.getBean("completeTaskHandler", TelegramHandler.class).handle()
                    .accept(new TelegramHandler.Request(OWNER.id(), updateId), Long.toString(taskId));
            server.verify();
            server.reset();
        }

        void addMeetingTasks(String ownerId, List<String> tasks) {
            context.getBean(TaskStore.class).addFromMeeting(ownerId, UUID.randomUUID(), tasks, now.get());
        }

        List<JsonNode> summary(long updateId, String argument, int expectedCount) {
            var messages = new ArrayList<JsonNode>();
            server.expect(times(expectedCount), requestTo("https://telegram.test/sendMessage"))
                    .andExpect(jsonPath("$.chat_id").value(202))
                    .andRespond(request -> {
                        messages.add(JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes()));
                        return SENT.createResponse(request);
                    });
            requestSummary(updateId, argument);
            server.verify();
            server.reset();
            return messages;
        }

        void expectPage(String firstButton, ResponseCreator response) {
            server.expect(requestTo("https://telegram.test/sendMessage"))
                    .andExpect(jsonPath("$.reply_markup.inline_keyboard[0][0].callback_data").value(firstButton))
                    .andRespond(response);
        }

        void requestSummary(long updateId, String argument) {
            context.getBean("summaryHandler", TelegramHandler.class).handle()
                    .accept(new TelegramHandler.Request(OWNER.id(), updateId), argument);
        }

        @Override
        public void close() {
            try (context) {
                server.verify();
            }
        }
    }
}
