package ru.zgys.personalassistant.telegram;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static ru.zgys.personalassistant.model.LanguageModelFixture.completion;
import static ru.zgys.personalassistant.telegram.TelegramBotFixture.CALDAV_URL;
import static ru.zgys.personalassistant.telegram.TelegramBotFixture.JSON;
import static ru.zgys.personalassistant.telegram.TelegramBotFixture.OWNER;
import static ru.zgys.personalassistant.telegram.TelegramBotFixture.SENT;
import static ru.zgys.personalassistant.telegram.TelegramBotFixture.calendarReport;
import static ru.zgys.personalassistant.telegram.TelegramBotFixture.event;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.scheduling.support.SimpleTriggerContext;
import ru.zgys.personalassistant.brief.MorningBrief;
import ru.zgys.personalassistant.mail.Inbox;
import ru.zgys.personalassistant.telegram.TelegramBotFixture.PausedResponse;

class MorningBriefTest {
    private static final Instant EIGHT = Instant.parse("2026-12-21T05:00:00Z");
    private static final Duration DAY = Duration.ofDays(1);
    private static final String SEND = "https://telegram.test/sendMessage";

    @TempDir
    Path directory;

    @Test
    void triggersDailyAtEightInMoscowEvenOnAHostInAnotherTimeZone() throws Exception {
        var schedule = MorningBrief.class.getMethod("sendDue").getAnnotation(Scheduled.class);
        var trigger = new CronTrigger(schedule.cron(), ZoneId.of(schedule.zone()));
        var clock = Clock.fixed(EIGHT.minusSeconds(1), ZoneOffset.ofHours(-5));
        var context = new SimpleTriggerContext(clock);
        assertThat(trigger.nextExecution(context)).isEqualTo(EIGHT);
        context.update(EIGHT, EIGHT.plusMillis(100), EIGHT.plusSeconds(45));
        assertThat(trigger.nextExecution(context)).isEqualTo(EIGHT.plus(DAY));
    }

    @Test
    void savesTheFirstWindowAndPreparedPagesBeforeSendingAndClosesOnlyOnConfirmation() throws Exception {
        var windows = new ArrayList<List<Instant>>();
        try (var bot = new TelegramBotFixture(database(), (start, end) -> {
            windows.add(List.of(start, end));
            return new Inbox.Selection("owner@example.test", 9, List.of(new Inbox.Mail(15, end.minusSeconds(1),
                    true, null, "team@example.test", "План", "Согласуйте план.")));
        })) {
            var morning = bot.context.getBean(MorningBrief.class);
            bot.now.set(EIGHT);
            morning.sendDue();
            assertThat(windows).isEmpty();
            assertThat(runs()).isEmpty();

            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT.minusMillis(1));
            bot.addMeetingTasks(OWNER.id(), List.of("Сверить отчёт"));
            morning.sendDue();
            assertThat(windows).isEmpty();
            assertThat(runs()).isEmpty();

            bot.model.expectCompletion().andRespond(completion("{\"important_ids\":[\"m-1\"]}"));
            bot.server.expect(requestTo(SEND)).andExpect(jsonPath("$.chat_id").value(202)).andExpect(request -> {
                var message = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                assertThat(message.path("text").asText()).contains("Бриф на 21.12.2026", "№1 Сверить отчёт",
                        "m-1 — План · team@example.test");
                var run = runs().getFirst();
                assertThat(run.date()).isEqualTo("2026-12-21");
                assertThat(run.start()).isEqualTo(EIGHT.minus(DAY));
                assertThat(run.end()).isEqualTo(EIGHT);
                assertThat(run.sent()).isNull();
                assertThat(run.prepared().at("/pages/0/text")).isEqualTo(message.get("text"));
                assertThat(run.prepared().at("/pages/0/keyboard/0/0/callback_data").asText()).isEqualTo("complete_task:1");
                assertThat(run.prepared().at("/mailByPage/0/0").asLong()).isOne();
            }).andRespond(SENT);
            bot.now.set(EIGHT.plusMillis(15));
            morning.sendDue();
            morning.sendDue();
            assertThat(windows).containsExactly(List.of(EIGHT.minus(DAY), EIGHT));
            assertThat(runs()).singleElement().satisfies(run -> assertThat(run.sent()).isEqualTo(bot.now.get()));
            bot.server.verify();
            bot.server.reset();
            bot.markUnimportant(OWNER.id(), 99, "m-1", "Отметил письмо как ошибочно включённое в бриф.");
        }
    }

    @Test
    void mailFailureAndManualSummaryDoNotShiftTheNextScheduledWindow() throws Exception {
        var windows = new ArrayList<List<Instant>>();
        Instant manual = EIGHT.plusSeconds(7200);
        Instant tomorrow = EIGHT.plus(DAY);
        try (var bot = new TelegramBotFixture(database(), (start, end) -> {
            windows.add(List.of(start, end));
            if (end.equals(EIGHT)) {
                throw new Inbox.Unavailable();
            }
            return new Inbox.Selection("owner@example.test", 9, List.of());
        })) {
            var morning = bot.context.getBean(MorningBrief.class);
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT.plusSeconds(1));
            var partial = bot.captureSummary();
            morning.sendDue();
            String text = partial.get(5, SECONDS).path("text").asText();
            assertThat(text).contains("Бриф на 21.12.2026", "Почта недоступна.");
            var first = runs().getFirst();
            assertThat(first.sent()).isEqualTo(EIGHT.plusSeconds(1));
            assertThat(first.prepared().at("/pages/0/text").asText()).isEqualTo(text);
            bot.server.reset();

            bot.now.set(manual);
            bot.summary(1, "", 1);
            assertThat(runs()).containsExactly(first);

            bot.now.set(tomorrow.plusSeconds(2));
            var next = bot.captureSummary();
            morning.sendDue();
            assertThat(next.get(5, SECONDS).path("text").asText()).contains("Бриф на 22.12.2026", "Важных писем нет.");
            assertThat(windows).containsExactly(List.of(EIGHT.minus(DAY), EIGHT), List.of(EIGHT, manual),
                    List.of(EIGHT, tomorrow));
            assertThat(runs()).hasSize(2).contains(first);
            var second = runs().getLast();
            assertThat(second.start()).isEqualTo(EIGHT);
            assertThat(second.end()).isEqualTo(tomorrow);
            assertThat(second.sent()).isEqualTo(tomorrow.plusSeconds(2));
        }
    }

    @Test
    void reportsMissingSourcesInTheScheduledBrief() throws Exception {
        try (var bot = new TelegramBotFixture(database())) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT);
            var result = bot.captureSummary();
            bot.context.getBean(MorningBrief.class).sendDue();
            assertThat(result.get(5, SECONDS).path("text").asText())
                    .contains("Открытых задач нет.", "Календарь недоступен.", "Почта недоступна.");
            assertThat(runs().getFirst().sent()).isEqualTo(EIGHT);
        }
    }

    @Test
    void leavesThePreparedBriefOpenWhenTelegramRejectsTheLastPage() throws Exception {
        try (var bot = new TelegramBotFixture(database())) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT);
            bot.addMeetingTasks(OWNER.id(), IntStream.rangeClosed(1, 11).mapToObj(i -> "Задача " + i).toList());
            bot.expectPage("complete_task:1", SENT);
            bot.expectPage("complete_task:11", withServerError());
            bot.context.getBean(MorningBrief.class).sendDue();
            var run = runs().getFirst();
            assertThat(run.prepared().path("pages").size()).isEqualTo(2);
            assertThat(run.sent()).isNull();
        }
    }

    @Test
    void lateWakeupLeavesOnlyTheRemainingSourceBudgetAndStillIncludesReadyMeetings() throws Exception {
        var nanos = new AtomicLong();
        try (var bot = new TelegramBotFixture(database(), Runnable::run, nanos::get, true, (start, end) -> {
            nanos.addAndGet(Duration.ofSeconds(2).toNanos());
            return new Inbox.Selection("owner@example.test", 9, List.of());
        }, Duration.ofMinutes(2))) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT.plusSeconds(44));
            bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(calendarReport(
                    event("demo", "DTSTART:20261221T090000Z\nSUMMARY:Демо")));
            var result = bot.captureSummary();
            bot.context.getBean(MorningBrief.class).sendDue();
            assertThat(result.get(5, SECONDS).path("text").asText()).contains("12:00 — Демо", "Почта недоступна.");
        }
    }

    @Test
    void sendsReadySectionsWhileMailIsStillBlockedAndIgnoresItsLateResult() throws Exception {
        try (var worker = Executors.newVirtualThreadPerTaskExecutor(); var blocked = new PausedResponse(1);
                var bot = new TelegramBotFixture(database(), worker, System::nanoTime, true, (start, end) -> {
                    blocked.awaitRelease();
                    return new Inbox.Selection("owner@example.test", 9, List.of());
                }, Duration.ofSeconds(1))) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT);
            bot.addMeetingTasks(OWNER.id(), List.of("Сверить отчёт"));
            bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(calendarReport(
                    event("demo", "DTSTART:20261221T090000Z\nSUMMARY:Демо")));
            var result = bot.captureSummary();
            var morning = bot.context.getBean(MorningBrief.class);
            var launch = worker.submit(morning::sendDue);
            assertThat(blocked.started.await(5, SECONDS)).isTrue();
            launch.get(5, SECONDS);
            var message = result.get(5, SECONDS);
            assertThat(message.path("text").asText()).contains("№1 Сверить отчёт", "12:00 — Демо", "Почта недоступна.");
            assertThat(blocked.interrupted.await(5, SECONDS)).isTrue();
            blocked.release();
            worker.shutdown();
            assertThat(worker.awaitTermination(5, SECONDS)).isTrue();
            var run = runs().getFirst();
            assertThat(run.sent()).isEqualTo(EIGHT);
            assertThat(run.prepared().at("/pages/0/text")).isEqualTo(message.get("text"));
            assertThat(run.prepared().get("mailByPage").isEmpty()).isTrue();
        }
    }

    @Test
    void upgradesTheExistingBoundariesAndSeparatesRunsByOwnerAndDate() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database().toUri().toASCIIString());
                var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE brief_runs (owner_id TEXT NOT NULL, planned_date TEXT NOT NULL,
                        planned_at_ms INTEGER NOT NULL, PRIMARY KEY (owner_id, planned_date))
                    """);
            statement.executeUpdate("""
                    INSERT INTO brief_runs VALUES ('other-owner', '2026-12-21', %d),
                        ('workspace-owner', '2026-12-18', %d)
                    """.formatted(EIGHT.toEpochMilli(), EIGHT.minus(DAY.multipliedBy(3)).toEpochMilli()));
        }
        var windows = new ArrayList<List<Instant>>();
        try (var bot = new TelegramBotFixture(database(), (start, end) -> {
            windows.add(List.of(start, end));
            return new Inbox.Selection("owner@example.test", 9, List.of());
        })) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT);
            bot.server.expect(requestTo(SEND)).andRespond(SENT);
            bot.context.getBean(MorningBrief.class).sendDue();
            assertThat(windows).containsExactly(List.of(EIGHT.minus(DAY), EIGHT));
            assertThat(runs()).extracting(Run::date).containsExactly("2026-12-18", "2026-12-21");
        }
        try (var bot = new TelegramBotFixture(database())) {
            bot.now.set(EIGHT.plusSeconds(5));
            bot.context.getBean(MorningBrief.class).sendDue();
            assertThat(runs()).hasSize(2);
            assertThat(runs().getLast().sent()).isEqualTo(EIGHT);
        }
    }

    @Test
    void resumesTheSavedPagesAfterRestartBeforeDeliveryWithoutRereadingSources() throws Exception {
        var queued = new ArrayList<Runnable>();
        var attempts = new AtomicLong();
        Run saved;
        try (var bot = new TelegramBotFixture(database(), work -> {
            if (attempts.incrementAndGet() <= 2) {
                work.run();
            } else {
                queued.add(work);
            }
        }, System::nanoTime, false, (start, end) -> new Inbox.Selection("owner@example.test", 9,
                List.of(new Inbox.Mail(15, end.minusSeconds(1), true, null, "team@example.test", "План", "План"))))) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT);
            bot.addMeetingTasks(OWNER.id(), List.of("Первая задача"));
            bot.model.expectCompletion().andRespond(completion("{\"important_ids\":[\"m-1\"]}"));
            var morning = bot.context.getBean(MorningBrief.class);
            morning.sendDue();
            morning.sendDue();
            assertThat(queued).hasSize(1);
            saved = runs().getFirst();
            assertThat(saved.sent()).isNull();
            assertThat(saved.prepared().at("/pages/0/text").asText())
                    .contains("m-1 — План", "Календарь недоступен.", "Первая задача");
        }
        try (var bot = new TelegramBotFixture(database(), (start, end) -> {
            throw new AssertionError("Неожиданный повтор сбора");
        })) {
            bot.now.set(EIGHT.plusSeconds(600));
            bot.addMeetingTasks(OWNER.id(), List.of("Новая задача"));
            bot.server.expect(requestTo(SEND))
                    .andExpect(jsonPath("$.text").value(saved.prepared().at("/pages/0/text").asText()))
                    .andExpect(jsonPath("$.reply_markup.inline_keyboard[0][0].callback_data").value("complete_task:1"))
                    .andRespond(SENT);
            var morning = bot.context.getBean(MorningBrief.class);
            morning.sendDue();
            morning.sendDue();
            assertThat(runs().getFirst().prepared()).isEqualTo(saved.prepared());
            assertThat(runs().getFirst().sent()).isEqualTo(bot.now.get());
            bot.server.verify();
            bot.server.reset();
            bot.markUnimportant(OWNER.id(), 99, "m-1", "Отметил письмо как ошибочно включённое в бриф.");
        }
    }

    @Test
    void concurrentCallsClaimOnceAndARejectedDeliveryCanRetry() throws Exception {
        try (var bot = new TelegramBotFixture(database()); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT);
            var morning = bot.context.getBean(MorningBrief.class);
            try (var blocked = new PausedResponse(1)) {
                bot.server.expect(requestTo(SEND)).andRespond(request -> {
                    blocked.awaitRelease();
                    return withServerError().createResponse(request);
                });
                var first = threads.submit(morning::sendDue);
                assertThat(blocked.started.await(5, SECONDS)).isTrue();
                threads.submit(morning::sendDue).get(5, SECONDS);
                blocked.release();
                first.get(5, SECONDS);
            }
            bot.server.verify();
            bot.server.reset();
            var saved = runs().getFirst();
            assertThat(saved.sent()).isNull();
            var retry = bot.captureSummary();
            morning.sendDue();
            assertThat(runs().getFirst().sent()).isEqualTo(EIGHT);
            assertThat(retry.get(5, SECONDS).path("text")).isEqualTo(saved.prepared().at("/pages/0/text"));
        }
    }

    @Test
    void recoversFromActivationInOrderUsingHistoricalTasksMailAndMeetings() throws Exception {
        try (var bot = new TelegramBotFixture(database())) {
            bot.now.set(EIGHT.minus(DAY).plusSeconds(5));
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.context.getBean(MorningBrief.class).recover();
            assertThat(runs()).isEmpty();
            bot.addMeetingTasks(OWNER.id(), List.of("Старая"));
            bot.now.set(EIGHT.plusSeconds(1));
            bot.complete(1, 1);
            bot.now.set(EIGHT.plus(DAY));
            bot.addMeetingTasks(OWNER.id(), List.of("Вторая"));
            bot.now.set(EIGHT.plus(DAY.multipliedBy(2)));
            bot.complete(2, 2);
        }
        var windows = new ArrayList<List<Instant>>();
        try (var bot = new TelegramBotFixture(database(), Runnable::run, System::nanoTime, true, (start, end) -> {
            windows.add(List.of(start, end));
            return new Inbox.Selection("owner@example.test", 9, List.of());
        })) {
            bot.now.set(EIGHT.plus(DAY.multipliedBy(2)).plusSeconds(3600));
            for (int day = 21; day <= 23; day++) {
                bot.calendarServer.expect(requestTo(CALDAV_URL)).andRespond(calendarReport(
                        event("demo" + day, "DTSTART:202612" + day + "T090000Z\nSUMMARY:Демо " + day)));
            }
            var first = bot.captureSummary();
            var second = bot.captureSummary();
            var third = bot.captureSummary();
            var morning = bot.context.getBean(MorningBrief.class);
            morning.recover();
            morning.recover();
            assertThat(first.get(5, SECONDS).path("text").asText())
                    .contains("21.12.2026", "№1 Старая", "12:00 — Демо 21").doesNotContain("Вторая");
            assertThat(second.get(5, SECONDS).path("text").asText())
                    .contains("22.12.2026", "№2 Вторая", "12:00 — Демо 22").doesNotContain("Старая");
            assertThat(third.get(5, SECONDS).path("text").asText())
                    .contains("23.12.2026", "Открытых задач нет.", "12:00 — Демо 23");
            assertThat(windows).containsExactly(List.of(EIGHT.minus(DAY), EIGHT), List.of(EIGHT, EIGHT.plus(DAY)),
                    List.of(EIGHT.plus(DAY), EIGHT.plus(DAY.multipliedBy(2))));
            assertThat(runs()).hasSize(3).allMatch(run -> run.sent().equals(bot.now.get()));
        }
    }

    @Test
    void todayDoesNotWaitForRecoveryAndManualSummaryDoesNotChangeTheScheduledRun() throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor(); var blocked = new PausedResponse(1);
                var bot = new TelegramBotFixture(database(), (start, end) -> {
                    if (end.equals(EIGHT)) {
                        blocked.awaitRelease();
                    }
                    return new Inbox.Selection("owner@example.test", 9, List.of());
                })) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            var morning = bot.context.getBean(MorningBrief.class);
            bot.now.set(EIGHT.minusSeconds(1));
            morning.recover();
            bot.now.set(EIGHT.plus(DAY).minusSeconds(1));
            var recovering = threads.submit(morning::recover);
            assertThat(blocked.started.await(5, SECONDS)).isTrue();
            bot.now.set(EIGHT.plus(DAY));
            var current = bot.captureSummary();
            morning.sendDue();
            assertThat(current.get(5, SECONDS).path("text").asText()).contains("22.12.2026");
            var today = runs().getLast();
            assertThat(today.sent()).isEqualTo(EIGHT.plus(DAY));
            assertThat(today.start()).isEqualTo(EIGHT);
            bot.server.verify();
            bot.server.reset();
            bot.now.set(EIGHT.plus(DAY).plusSeconds(5));
            bot.summary(11, "", 1);
            assertThat(runs().getLast()).isEqualTo(today);
            var prior = bot.captureSummary();
            blocked.release();
            recovering.get(5, SECONDS);
            assertThat(prior.get(5, SECONDS).path("text").asText()).contains("21.12.2026");
            assertThat(runs().getLast()).isEqualTo(today);
        }
    }

    @Test
    void failedRecoveryMustFinishBeforeTheNextMissedDate() throws Exception {
        try (var bot = new TelegramBotFixture(database())) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            var morning = bot.context.getBean(MorningBrief.class);
            bot.now.set(EIGHT.minusSeconds(5));
            morning.recover();
            bot.now.set(EIGHT.plus(DAY).plusSeconds(3600));
            bot.server.expect(requestTo(SEND)).andRespond(withServerError());
            morning.recover();
            bot.server.verify();
            bot.server.reset();
            var first = bot.captureSummary();
            var second = bot.captureSummary();
            morning.recover();
            assertThat(first.get(5, SECONDS).path("text").asText()).contains("21.12.2026");
            assertThat(second.get(5, SECONDS).path("text").asText()).contains("22.12.2026");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retriesTheConfirmationInProcessAndOnlyReplaysTheSavedMessageAfterRestart(boolean restart) throws Exception {
        JsonNode message;
        try (var bot = new TelegramBotFixture(database());
                var connection = DriverManager.getConnection("jdbc:sqlite:" + database().toUri().toASCIIString());
                var statement = connection.createStatement()) {
            bot.context.getBean(OwnerChatBinding.class).confirm();
            bot.now.set(EIGHT);
            bot.addMeetingTasks(OWNER.id(), List.of("Первая задача"));
            statement.executeUpdate("""
                    CREATE TRIGGER lose_confirmation BEFORE UPDATE OF sent_at_ms ON brief_runs
                    WHEN NEW.sent_at_ms IS NOT NULL BEGIN SELECT RAISE(ABORT, 'interrupted'); END
                    """);
            var first = bot.captureSummary();
            var morning = bot.context.getBean(MorningBrief.class);
            morning.sendDue();
            message = first.get(5, SECONDS);
            bot.server.verify();
            bot.server.reset();
            assertThat(runs().getFirst().sent()).isNull();

            statement.executeUpdate("DROP TRIGGER lose_confirmation");
            bot.addMeetingTasks(OWNER.id(), List.of("Вторая задача"));
            if (!restart) {
                bot.now.set(EIGHT.plusSeconds(60));
                morning.recover();
                assertThat(runs().getFirst().sent()).isEqualTo(EIGHT);
                return;
            }
        }
        try (var bot = new TelegramBotFixture(database())) {
            bot.now.set(EIGHT.plusSeconds(60));
            var retry = bot.captureSummary();
            var morning = bot.context.getBean(MorningBrief.class);
            morning.recover();
            assertThat(runs().getFirst().sent()).isEqualTo(bot.now.get());
            assertThat(retry.get(5, SECONDS)).isEqualTo(message);
            morning.recover();
        }
    }

    private Path database() {
        return directory.resolve("brief.sqlite3");
    }

    private List<Run> runs() throws IOException {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database().toUri().toASCIIString());
                var statement = connection.createStatement(); var rows = statement.executeQuery("""
                        SELECT planned_date, window_start_ms, planned_at_ms, prepared_json, sent_at_ms
                        FROM brief_runs WHERE owner_id = 'workspace-owner' ORDER BY planned_date
                        """)) {
            var result = new ArrayList<Run>();
            while (rows.next()) {
                var sent = rows.getObject(5) == null ? null : Instant.ofEpochMilli(rows.getLong(5));
                var prepared = rows.getString(4);
                result.add(new Run(rows.getString(1), Instant.ofEpochMilli(rows.getLong(2)),
                        Instant.ofEpochMilli(rows.getLong(3)), prepared == null ? null : JSON.readTree(prepared), sent));
            }
            return result;
        } catch (SQLException ex) {
            throw new IOException(ex);
        }
    }

    private record Run(String date, Instant start, Instant end, JsonNode prepared, Instant sent) {}
}
