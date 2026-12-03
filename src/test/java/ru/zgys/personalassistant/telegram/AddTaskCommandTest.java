package ru.zgys.personalassistant.telegram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.tasks.TaskReminders;

class AddTaskCommandTest {
    private static final TelegramOwner OWNER = new TelegramOwner("workspace-owner", 101, 202);
    private static final String MISSING_TEXT = "Напишите текст задачи после /add_task.";
    private static final String INVALID_DUE =
            "Проверьте дедлайн. Например, --due 2026-12-01 или --due 2026-12-01 14:30 (МСК).";
    private static final ResponseCreator SENT = withSuccess("{\"ok\":true,\"result\":{}}", MediaType.APPLICATION_JSON);

    @TempDir
    Path tempDirectory;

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
            RestClient.Builder client = RestClient.builder().baseUrl("https://telegram.test");
            server = MockRestServiceServer.bindTo(client).build();
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("testDatabase",
                    Map.of("assistant.sqlite.path", database.toString())));
            context.registerBean(TelegramApi.class, () -> new TelegramApi(client.build(), OWNER, new ObjectMapper()));
            context.registerBean(InstantSource.class, () -> now::get);
            context.scan("ru.zgys.personalassistant.tasks");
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

        @Override
        public void close() {
            try (context) {
                server.verify();
            }
        }
    }
}
