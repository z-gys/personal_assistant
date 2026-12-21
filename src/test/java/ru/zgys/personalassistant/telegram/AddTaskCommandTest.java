package ru.zgys.personalassistant.telegram;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.xpath;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static ru.zgys.personalassistant.model.LanguageModelFixture.completion;

import java.io.IOException;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;
import javax.xml.xpath.XPathExpressionException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.mail.Inbox;
import ru.zgys.personalassistant.model.LanguageModel;
import ru.zgys.personalassistant.model.LanguageModelFixture;
import ru.zgys.personalassistant.tasks.TaskReminders;
import ru.zgys.personalassistant.tasks.TaskStore;

class AddTaskCommandTest {
    private static final TelegramOwner OWNER = new TelegramOwner("workspace-owner", 101, 202);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MISSING_TEXT = "Напишите текст задачи после /add_task.";
    private static final String INVALID_DUE =
            "Проверьте дедлайн. Например, --due 2026-12-01 или --due 2026-12-01 14:30 (МСК).";
    private static final ResponseCreator SENT = withSuccess("{\"ok\":true,\"result\":{}}", MediaType.APPLICATION_JSON);
    private static final String CALDAV_URL = "https://caldav.yandex.ru/calendars/synthetic/events/";
    private static final Duration SHORT_BRIEF_TIMEOUT = Duration.ofSeconds(2);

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
    void showsOnlyOneOffMeetingsOverlappingTheMoscowDay() throws XPathExpressionException {
        try (var bot = new Fixture(database(), Runnable::run, System::nanoTime, true)) {
            bot.now.set(Instant.parse("2026-12-01T21:15:00Z"));
            bot.addMeetingTasks(OWNER.id(), List.of("Подготовить отчёт"));
            var namespaces = Map.of("c", "urn:ietf:params:xml:ns:caldav");
            bot.calendarServer.expect(requestTo(CALDAV_URL))
                    .andExpect(method(HttpMethod.valueOf("REPORT")))
                    .andExpect(header("Depth", "1"))
                    .andExpect(header("Authorization", "Basic Zml4dHVyZTpyZWFkLW9ubHk="))
                    .andExpect(xpath("//c:time-range/@start", namespaces).string("20261201T210000Z"))
                    .andExpect(xpath("//c:time-range/@end", namespaces).string("20261202T210000Z"))
                    .andExpect(xpath("//c:calendar-data/c:expand", namespaces).doesNotExist())
                    .andExpect(xpath("contains(//c:timezone, 'TZID:Europe/Moscow')", namespaces).booleanValue(true))
                    .andRespond(calendarReport(
                            event("local", "DTSTART:20261202T081500\nSUMMARY:Демо\\, итоги\n  и план"),
                            event("end", "DTSTART:20261202T210000Z\nSUMMARY:Следующий день"),
                            event("before", "DTSTART:20261201T200000Z\nDTEND:20261201T210000Z\nSUMMARY:Завершилась"),
                            event("overnight", "DTSTART:20261201T205900Z\nDURATION:PT2M\nSUMMARY:Переход"),
                            event("start", "DTSTART:20261201T210000Z\nSUMMARY:Ровно в полночь"),
                            event("all-day", "DTSTART;VALUE=DATE:20261202\nSUMMARY:Выезд"),
                            event("zoned", "DTSTART;TZID=Asia/Yekaterinburg:20261202T123000\nSUMMARY:Интервью"),
                            """
                            BEGIN:VTIMEZONE
                            TZID:Sample/PlusFour
                            BEGIN:STANDARD
                            DTSTART:19700101T000000
                            TZOFFSETFROM:+0400
                            TZOFFSETTO:+0400
                            END:STANDARD
                            END:VTIMEZONE
                            """ + event("custom-zone", "DTSTART;TZID=Sample/PlusFour:20261202T153000\nSUMMARY:Обсуждение"),
                            event("series", "DTSTART:20261202T090000Z\nRRULE:FREQ=WEEKLY\nSUMMARY:Первый экземпляр")
                                    + event("series", "RECURRENCE-ID:20261209T090000Z\n"
                                            + "DTSTART:20261202T150000Z\nSUMMARY:Перенос экземпляра"),
                            event("explicit", "DTSTART:20261202T100000Z\nRDATE:20261209T100000Z\nSUMMARY:Серия дат"),
                            event("detached", "RECURRENCE-ID:20261202T090000Z\n"
                                    + "DTSTART:20261202T160000Z\nSUMMARY:Отдельный экземпляр"),
                            event("cancelled", "DTSTART:20261202T140000Z\nSTATUS:CANCELLED\nSUMMARY:Отмена")));

            var summary = bot.summary(1, "", 1).getFirst();
            assertThat(summary.path("text").asText()).isEqualTo("""
                    Бриф на 02.12.2026

                    Открытые задачи

                    №1 Подготовить отчёт

                    Встречи

                    01.12 в 23:59 — Переход
                    00:00 — Ровно в полночь
                    Весь день — Выезд
                    08:15 — Демо, итоги и план
                    10:30 — Интервью
                    14:30 — Обсуждение""");
            assertThat(buttons(summary)).containsExactly("complete_task:1");
        }
    }

    @Test
    void distinguishesAnEmptyCalendarFromAnIncompleteCalDavResponse() {
        try (var bot = new Fixture(database(), Runnable::run, System::nanoTime, true)) {
            bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(calendarReport());
            bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(calendarResponse("""
                    <d:response><d:href>/denied.ics</d:href><d:status>HTTP/1.1 403 Forbidden</d:status></d:response>
                    """));
            bot.addMeetingTasks(OWNER.id(), List.of("Открытая задача"));
            var empty = bot.summary(1, "", 1).getFirst();
            assertThat(empty.path("text").asText()).endsWith("Встречи\n\nНерегулярных встреч нет.");
            var failed = bot.summary(2, "", 1).getFirst();
            assertThat(failed.path("text").asText()).contains("Открытая задача")
                    .endsWith("Встречи\n\nКалендарь недоступен. Попробуйте позже.");
            assertThat(buttons(failed)).containsExactly("complete_task:1");
        }
    }

    @Test
    void showsPreparationSummaryAndBareMeetingFromTheSameCalendarDay() {
        try (var bot = new Fixture(database(), Runnable::run, System::nanoTime, true)) {
            bot.now.set(Instant.parse("2026-12-01T22:00:00Z"));
            bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(calendarReport(
                    event("discuss", "DTSTART:20261202T080000Z\nSUMMARY:Пилот\n"
                            + "DESCRIPTION:Обсудим итоги пилота. Команда сверит результаты опроса."),
                    event("blank", "DTSTART:20261202T070000Z\nSUMMARY:Знакомство\nDESCRIPTION:\u00a0"),
                    event("prepare", "DTSTART:20261202T060000Z\nSUMMARY:Подготовка к релизу\n"
                            + "DESCRIPTION:Заранее сверьте план выпуска с журналом изменений и выпишите расхождения."),
                    event("series", "DTSTART:20261202T100000Z\nRRULE:FREQ=WEEKLY\n"
                            + "DESCRIPTION:Прочитайте протокол еженедельной встречи.")));
            bot.model.expectCompletion().andExpect(request -> {
                var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                var input = JSON.readTree(body.at("/messages/1/content").asText());
                assertThat(input).isEqualTo(JSON.readTree("""
                        {"meetings":[
                          {"meeting_id":1,"description":"Заранее сверьте план выпуска с журналом изменений и выпишите расхождения."},
                          {"meeting_id":3,"description":"Обсудим итоги пилота. Команда сверит результаты опроса."}
                        ]}
                        """));
                assertThat(body.at("/response_format/schema/properties/notes/items/properties/sentences/maxItems").asInt())
                        .isEqualTo(2);
            }).andRespond(completion("""
                    {"notes":[
                      {"meeting_id":3,"kind":"summary","sentences":["На встрече обсудят итоги пилота.","Команда сверит результаты опроса."]},
                      {"meeting_id":1,"kind":"preparation","sentences":["Сверьте план выпуска с журналом изменений и выпишите расхождения."]}
                    ]}
                    """));

            var message = bot.summary(1, "", 1).getFirst();
            assertThat(message.path("text").asText()).endsWith("""
                    Встречи

                    09:00 — Подготовка к релизу
                    Подготовка — Сверьте план выпуска с журналом изменений и выпишите расхождения.
                    10:00 — Знакомство
                    11:00 — Пилот
                    Кратко — На встрече обсудят итоги пилота. Команда сверит результаты опроса.""");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"notes\":[]}",
            "{\"notes\":[{\"meeting_id\":2,\"kind\":\"summary\",\"sentences\":[\"Неверная сводка.\"]}]}",
            "{\"notes\":[{\"meeting_id\":1,\"kind\":\"summary\",\"sentences\":[\"Первая сводка.\"]},"
                    + "{\"meeting_id\":1,\"kind\":\"preparation\",\"sentences\":[\"Сверьте вторую сводку.\"]}]}",
            "{\"notes\":[{\"meeting_id\":1,\"kind\":\"summary\","
                    + "\"sentences\":[\"Итоги уже собрали. Обсудят план. Подтвердят даты.\"]}]}"
    })
    void keepsTasksAndMeetingTimeWhenTheModelOutputIsInvalid(String answer) {
        try (var bot = new Fixture(database(), Runnable::run, System::nanoTime, true)) {
            bot.now.set(Instant.parse("2026-12-01T22:00:00Z"));
            bot.addMeetingTasks(OWNER.id(), List.of("Подготовить отчёт"));
            bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(calendarReport(
                    event("release", "DTSTART:20261202T060000Z\nSUMMARY:Релиз\nDESCRIPTION:Обсудим итоги.")));
            bot.model.expectCompletion().andRespond(completion(answer));

            var message = bot.summary(1, "", 1).getFirst();
            assertThat(message.path("text").asText()).contains("№1 Подготовить отчёт")
                    .endsWith("09:00 — Релиз\n\nПодсказки к встречам недоступны.");
            assertThat(buttons(message)).containsExactly("complete_task:1");
        }
    }

    @Test
    void showsImportantReadAndUnreadMailWithIdsCommittedBeforeSendingTheBrief() {
        Instant now = Instant.parse("2026-12-07T10:30:00Z");
        Inbox inbox = (start, end) -> {
            assertThat(start).isEqualTo(Instant.parse("2026-12-06T10:30:00Z"));
            assertThat(end).isEqualTo(now);
            return new Inbox.Selection("owner@example.test", 90, List.of(
                    new Inbox.Mail(22, end.minusSeconds(1), true, "<read@example.test>", "team@example.test",
                            "Окно обновления", "Подтвердите готовность команды."),
                    new Inbox.Mail(18, end.minusSeconds(2), false, "<newsletter@example.test>", "news@example.test",
                            "Рассылка", "Все операции завершились успешно."),
                    new Inbox.Mail(15, start, false, "<unread@example.test>", "release@example.test",
                            "Блокировка релиза", "Пришлите расписание миграции.")));
        };

        for (long update = 1; update <= 2; update++) {
            try (var bot = new Fixture(database(), inbox)) {
                bot.now.set(now);
                bot.model.expectCompletion().andExpect(request -> {
                    var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                    var input = JSON.readTree(body.at("/messages/1/content").asText());
                    assertThat(input).isEqualTo(JSON.readTree("""
                            {"messages":[
                              {"id":"m-1","from":"team@example.test","subject":"Окно обновления","body":"Подтвердите готовность команды."},
                              {"id":"m-2","from":"news@example.test","subject":"Рассылка","body":"Все операции завершились успешно."},
                              {"id":"m-3","from":"release@example.test","subject":"Блокировка релиза","body":"Пришлите расписание миграции."}
                            ]}
                            """));
                }).andRespond(completion("{\"important_ids\":[\"m-3\",\"m-1\"]}"));
                bot.server.expect(requestTo("https://telegram.test/sendMessage")).andExpect(request -> {
                    var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                    assertThat(body.path("text").asText()).endsWith("""
                            Важные письма

                            m-1 — Окно обновления · team@example.test
                            m-2 — Блокировка релиза · release@example.test""");
                    assertThat(shownMail()).containsExactly(
                            new MailRow(1, OWNER.id(), "owner@example.test", 90, 22, "<read@example.test>"),
                            new MailRow(2, OWNER.id(), "owner@example.test", 90, 15, "<unread@example.test>"));
                }).andRespond(SENT);

                bot.requestSummary(update, "");
            }
        }
    }

    @Test
    void usesTheLatestPlanBoundaryForTheOwnerWithoutUpdatingIt() throws SQLException {
        Instant now = Instant.parse("2026-12-07T10:30:00Z");
        Instant planned = Instant.parse("2026-12-07T05:00:00Z");
        var windows = new ArrayList<List<Instant>>();
        try (var bot = new Fixture(database(), (start, end) -> {
            windows.add(List.of(start, end));
            return new Inbox.Selection("owner@example.test", 90, List.of());
        })) {
            executeSql("""
                    INSERT INTO brief_runs (owner_id, planned_date, planned_at_ms) VALUES
                    ('workspace-owner', '2026-12-06', %d), ('workspace-owner', '2026-12-07', %d),
                    ('workspace-owner', '2026-12-08', %d), ('other-owner', '2026-12-07', %d)
                    """.formatted(planned.minus(Duration.ofDays(1)).toEpochMilli(), planned.toEpochMilli(),
                    planned.plus(Duration.ofDays(1)).toEpochMilli(), planned.plusSeconds(60).toEpochMilli()));
            bot.now.set(now);
            assertThat(bot.summary(1, "", 1).getFirst().path("text").asText())
                    .endsWith("Важные письма\n\nВажных писем нет.");
            bot.now.set(now.plusSeconds(60));
            bot.summary(2, "", 1);
            bot.now.set(planned);
            bot.summary(3, "", 1);
        }
        assertThat(windows).containsExactly(List.of(planned, now), List.of(planned, now.plusSeconds(60)));
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database().toUri().toASCIIString());
                var sql = connection.createStatement(); var rows = sql.executeQuery("""
                        SELECT planned_date, planned_at_ms FROM brief_runs
                        WHERE owner_id='workspace-owner' ORDER BY planned_date
                        """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong(2)).isEqualTo(planned.minus(Duration.ofDays(1)).toEpochMilli());
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong(2)).isEqualTo(planned.toEpochMilli());
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong(2)).isEqualTo(planned.plus(Duration.ofDays(1)).toEpochMilli());
            assertThat(rows.next()).isFalse();
        }
    }

    @Test
    void classifiesAllBatchesAndRejectsAnIdOutsideTheBatch() throws IOException {
        Instant now = Instant.parse("2026-12-07T10:30:00Z");
        var messages = IntStream.rangeClosed(1, 9)
                .mapToObj(index -> new Inbox.Mail(index, now.minusSeconds(index), false, null,
                        "", "Письмо " + index, "Новые сведения.")).toList();
        try (var bot = new Fixture(database(), (start, end) -> new Inbox.Selection("owner@example.test", 90, messages))) {
            bot.now.set(now);
            bot.model.expectCompletion().andRespond(completion("{\"important_ids\":[]}"));
            bot.model.expectCompletion().andExpect(request -> {
                var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                var entries = JSON.readTree(body.at("/messages/1/content").asText()).get("messages");
                assertThat(entries.size()).isEqualTo(1);
                assertThat(entries.get(0).path("subject").asText()).isEqualTo("Письмо 9");
            }).andRespond(completion("{\"important_ids\":[\"m-1\"]}"));
            bot.model.expectCompletion().andRespond(completion("{\"important_ids\":[\"m-1\"]}"));
            bot.model.expectCompletion().andRespond(completion("{\"important_ids\":[\"m-2\"]}"));

            assertThat(bot.summary(1, "", 1).getFirst().path("text").asText()).endsWith("m-1 — Письмо 9");
            assertThat(bot.summary(2, "", 1).getFirst().path("text").asText())
                    .endsWith("Не удалось определить важные письма. Попробуйте позже.");
            assertThat(shownMail()).containsExactly(new MailRow(1, OWNER.id(), "owner@example.test", 90, 9, null));
        }
    }

    @Test
    void sendsCalendarAndTasksWhileMailIsStillBlocked() throws Exception {
        try (var worker = Executors.newVirtualThreadPerTaskExecutor(); var blockedMail = new PausedResponse(1);
                var bot = new Fixture(database(), worker, System::nanoTime, true, (start, end) -> {
                    blockedMail.awaitRelease();
                    return importantMail(end);
                }, SHORT_BRIEF_TIMEOUT)) {
            bot.now.set(Instant.parse("2026-12-07T08:00:00Z"));
            bot.addMeetingTasks(OWNER.id(), List.of("Проверить отчёт"));
            var calendarStarted = new CountDownLatch(1);
            bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(request -> {
                calendarStarted.countDown();
                return calendarReport(event("demo", "DTSTART:20261207T090000Z\nSUMMARY:Демо"))
                        .createResponse(request);
            });
            var sent = bot.captureSummary();

            bot.requestSummary(1, "");
            assertThat(blockedMail.started.await(5, SECONDS)).isTrue();
            assertThat(calendarStarted.await(5, SECONDS)).isTrue();
            var message = sent.get(5, SECONDS);
            assertThat(message.path("text").asText()).contains("№1 Проверить отчёт", "12:00 — Демо")
                    .endsWith("Почта недоступна. Попробуйте позже.");
            assertThat(buttons(message)).containsExactly("complete_task:1");
            assertThat(blockedMail.interrupted.await(5, SECONDS)).isTrue();
            blockedMail.release();
            worker.shutdown();
            assertThat(worker.awaitTermination(5, SECONDS)).isTrue();
            assertThat(shownMail()).isEmpty();
        }
    }

    @Test
    void sendsImportantMailWhileCalendarIsStillBlocked() throws Exception {
        try (var worker = Executors.newVirtualThreadPerTaskExecutor(); var blockedCalendar = new PausedResponse(1);
                var bot = new Fixture(database(), worker, System::nanoTime, true, (start, end) -> importantMail(end),
                        SHORT_BRIEF_TIMEOUT)) {
            bot.now.set(Instant.parse("2026-12-07T08:00:00Z"));
            bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(request -> {
                blockedCalendar.awaitRelease();
                return calendarReport(event("demo", "DTSTART:20261207T090000Z\nSUMMARY:Демо\nDESCRIPTION:Сверьте план."))
                        .createResponse(request);
            });
            bot.model.expectCompletion().andRespond(completion("{\"important_ids\":[\"m-1\"]}"));
            var sent = bot.captureSummary();

            bot.requestSummary(1, "");
            assertThat(blockedCalendar.started.await(5, SECONDS)).isTrue();
            assertThat(sent.get(5, SECONDS).path("text").asText())
                    .contains("Календарь недоступен. Попробуйте позже.", "m-1 — Согласование · team@example.test")
                    .doesNotContain("Демо");
            assertThat(shownMail()).hasSize(1);
            assertThat(blockedCalendar.interrupted.await(5, SECONDS)).isTrue();
            blockedCalendar.release();
            worker.shutdown();
            assertThat(worker.awaitTermination(5, SECONDS)).isTrue();
        }
    }

    @Test
    void showsCalendarWhenMailAndTaskStorageFail() throws SQLException {
        try (var bot = new Fixture(database(), Runnable::run, System::nanoTime, true, (start, end) -> {
            throw new Inbox.Unavailable();
        })) {
            bot.now.set(Instant.parse("2026-12-07T08:00:00Z"));
            executeSql("DROP TABLE tasks");
            bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(calendarReport(
                    event("demo", "DTSTART:20261207T090000Z\nSUMMARY:Демо")));

            var message = bot.summary(1, "", 1).getFirst();
            assertThat(message.path("text").asText()).contains("Не удалось получить список задач. Попробуйте позже.",
                    "12:00 — Демо", "Почта недоступна. Попробуйте позже.");
        }
    }

    @Test
    void keepsCalendarAndTasksWhenTheModelFailsInBothSections() throws Exception {
        try (var worker = Executors.newVirtualThreadPerTaskExecutor();
                var bot = new Fixture(database(), worker, System::nanoTime, true, (start, end) -> importantMail(end))) {
            expectBriefWithModelInput(bot);
            bot.model.expectCompletion().andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
            bot.model.expectCompletion().andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
            var sent = bot.captureSummary();

            bot.requestSummary(1, "");
            assertBriefWithoutModel(sent.get(5, SECONDS));
        }
    }

    @Test
    void sendsTheBriefWhenTheModelHangsAndDiscardsLateResultsWithoutSavingMailIds() throws Exception {
        try (var worker = Executors.newVirtualThreadPerTaskExecutor(); var blockedModel = new PausedResponse(2);
                var bot = new Fixture(database(), worker, System::nanoTime, true, (start, end) -> importantMail(end),
                        SHORT_BRIEF_TIMEOUT)) {
            expectBriefWithModelInput(bot);
            ResponseCreator modelReply = request -> {
                var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                var schema = body.at("/response_format/schema/properties");
                blockedModel.awaitRelease();
                String text = schema.has("notes") ? """
                        {"notes":[{"meeting_id":1,"kind":"preparation","sentences":["Сверьте план."]}]}
                        """ : "{\"important_ids\":[\"m-1\"]}";
                return completion(text).createResponse(request);
            };
            bot.model.expectCompletion().andRespond(modelReply);
            bot.model.expectCompletion().andRespond(modelReply);
            var sent = bot.captureSummary();

            bot.requestSummary(1, "");
            assertThat(blockedModel.started.await(5, SECONDS)).isTrue();
            assertBriefWithoutModel(sent.get(5, SECONDS));
            assertThat(blockedModel.interrupted.await(5, SECONDS)).isTrue();
            blockedModel.release();
            worker.shutdown();
            assertThat(worker.awaitTermination(5, SECONDS)).isTrue();
            assertThat(shownMail()).isEmpty();
        }
    }

    private static void expectBriefWithModelInput(Fixture bot) {
        bot.now.set(Instant.parse("2026-12-07T08:00:00Z"));
        bot.addMeetingTasks(OWNER.id(), List.of("Проверить отчёт"));
        bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(calendarReport(
                event("demo", "DTSTART:20261207T090000Z\nSUMMARY:Демо\nDESCRIPTION:Сверьте план.")));
    }

    private static void assertBriefWithoutModel(JsonNode message) {
        assertThat(message.path("text").asText()).contains("№1 Проверить отчёт", "12:00 — Демо",
                "Подсказки к встречам недоступны.", "Не удалось определить важные письма. Попробуйте позже.")
                .doesNotContain("Календарь недоступен", "Почта недоступна", "Согласование");
        assertThat(buttons(message)).containsExactly("complete_task:1");
    }

    private static Inbox.Selection importantMail(Instant end) {
        return new Inbox.Selection("owner@example.test", 90, List.of(new Inbox.Mail(15, end.minusSeconds(1),
                false, "<approval@example.test>", "team@example.test", "Согласование", "Проверьте заявку.")));
    }

    private static final class PausedResponse implements AutoCloseable {
        private final CountDownLatch started;
        private final CountDownLatch interrupted;
        private final CountDownLatch released = new CountDownLatch(1);

        PausedResponse(int callers) {
            started = new CountDownLatch(callers);
            interrupted = new CountDownLatch(callers);
        }

        void awaitRelease() {
            started.countDown();
            try {
                waitForRelease();
            } catch (InterruptedException ex) {
                interrupted.countDown();
                try {
                    waitForRelease();
                } catch (InterruptedException interruptedAgain) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void waitForRelease() throws InterruptedException {
            if (!released.await(10, SECONDS)) {
                throw new AssertionError("Тест не освободил задержанный ответ.");
            }
        }

        void release() {
            released.countDown();
        }

        @Override
        public void close() {
            release();
        }
    }

    private List<MailRow> shownMail() throws IOException {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database().toUri().toASCIIString());
                var sql = connection.createStatement(); var result = sql.executeQuery("""
                        SELECT id, owner_id, account, uid_validity, imap_uid, message_id FROM brief_mail ORDER BY id
                        """)) {
            var rows = new ArrayList<MailRow>();
            while (result.next()) {
                rows.add(new MailRow(result.getLong(1), result.getString(2), result.getString(3), result.getLong(4),
                        result.getLong(5), result.getString(6)));
            }
            return rows;
        } catch (SQLException ex) {
            throw new IOException(ex);
        }
    }

    private record MailRow(long id, String owner, String account, long uidValidity, long uid, String messageId) {}

    private static String event(String uid, String properties) {
        return "BEGIN:VEVENT\nUID:" + uid + "\nDTSTAMP:20261101T120000Z\n" + properties + "\nEND:VEVENT\n";
    }

    private static ResponseCreator calendarReport(String... resources) {
        var responses = new StringBuilder();
        for (int i = 0; i < resources.length; i++) {
            responses.append("""
                    <d:response><d:href>/%d.ics</d:href><d:propstat><d:prop><c:calendar-data><![CDATA[BEGIN:VCALENDAR
                    VERSION:2.0
                    PRODID:-//Test//RU
                    %sEND:VCALENDAR
                    ]]></c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                    """.formatted(i, resources[i]));
        }
        return calendarResponse(responses.toString());
    }

    private static ResponseCreator calendarResponse(String responses) {
        return withStatus(HttpStatus.MULTI_STATUS).contentType(MediaType.APPLICATION_XML).body("""
                <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                %s</d:multistatus>
                """.formatted(responses));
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
        private final MockRestServiceServer calendarServer;
        private final LanguageModelFixture model = new LanguageModelFixture();
        private final TelegramHandler handler;
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());

        Fixture(Path database) {
            this(database, Runnable::run);
        }

        Fixture(Path database, Inbox inbox) {
            this(database, Runnable::run, System::nanoTime, false, inbox);
        }

        Fixture(Path database, Executor worker) {
            this(database, worker, System::nanoTime);
        }

        Fixture(Path database, Executor worker, LongSupplier nanos) {
            this(database, worker, nanos, false);
        }

        Fixture(Path database, Executor worker, LongSupplier nanos, boolean withCalendar) {
            this(database, worker, nanos, withCalendar, null);
        }

        Fixture(Path database, Executor worker, LongSupplier nanos, boolean withCalendar, Inbox inbox) {
            this(database, worker, nanos, withCalendar, inbox, null);
        }

        Fixture(Path database, Executor worker, LongSupplier nanos, boolean withCalendar, Inbox inbox,
                Duration briefTimeout) {
            RestClient.Builder client = RestClient.builder().baseUrl("https://telegram.test");
            server = MockRestServiceServer.bindTo(client).build();
            var environment = new MockEnvironment() {
                @Override
                public Map<String, Object> getSystemEnvironment() {
                    return withCalendar ? Map.of("CALDAV_LOGIN", "fixture", "CALDAV_APP_PASSWORD", "read-only") : Map.of();
                }
            };
            environment.setProperty("assistant.sqlite.path", database.toString());
            if (briefTimeout != null) {
                environment.setProperty("assistant.brief.collection-timeout", briefTimeout.toString());
            }
            context.setEnvironment(environment);
            context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
            if (withCalendar) {
                environment.setProperty("CALDAV_URL", CALDAV_URL);
                var calendarClient = RestClient.builder();
                calendarServer = MockRestServiceServer.bindTo(calendarClient).build();
                context.addBeanFactoryPostProcessor(
                        beans -> beans.registerSingleton("calDavRestClient", calendarClient.build()));
            } else {
                calendarServer = null;
            }
            var timers = new TelegramConfiguration().telegramOperationTimers();
            context.registerBean("telegramOperationTimers", ScheduledThreadPoolExecutor.class, () -> timers);
            context.registerBean(TelegramApi.class, () -> new TelegramApi(client.build(), OWNER, JSON, nanos, timers));
            context.registerBean(TelegramOwner.class, () -> OWNER);
            context.register(OwnerChatBinding.class);
            context.registerBean(InstantSource.class, () -> now::get);
            context.registerBean(ObjectMapper.class, () -> JSON);
            context.registerBean(LanguageModel.class, model::model);
            if (inbox != null) {
                context.registerBean(Inbox.class, () -> inbox);
            }
            context.registerBean("telegramOperationWorkers", Executor.class, () -> worker);
            context.registerBean("telegramNanoTime", LongSupplier.class, () -> nanos);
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

        CompletableFuture<JsonNode> captureSummary() {
            var sent = new CompletableFuture<JsonNode>();
            server.expect(requestTo("https://telegram.test/sendMessage")).andRespond(request -> {
                sent.complete(JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes()));
                return SENT.createResponse(request);
            });
            return sent;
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
                model.verify();
                if (calendarServer != null) {
                    calendarServer.verify();
                }
            }
        }
    }
}
