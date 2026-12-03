package ru.zgys.personalassistant.tasks;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskMetricsTest {
    private static final String OWNER = "workspace-owner";
    private static final Instant DEADLINE = Instant.parse("2026-12-01T15:00:00Z");
    private static final Instant CREATED = DEADLINE.minusSeconds(7200);
    private static final Instant AS_OF = DEADLINE.plusSeconds(3600);

    @TempDir
    Path directory;

    private TaskStore tasks;
    private TaskMetrics metrics;
    private long updateId;

    @BeforeEach
    void openDatabase() throws Exception {
        tasks = new TaskStore(directory.resolve("tasks.sqlite3").toString());
        metrics = new TaskMetrics(tasks);
    }

    @Test
    void countsEveryDueTaskIncludingEarlyCompletionsAndOpenTasks() {
        complete(add("Выполнена заранее", DEADLINE), DEADLINE.minusMillis(1));
        complete(add("Выполнена ровно в срок", AS_OF), AS_OF);
        complete(add("Выполнена с опозданием", DEADLINE), DEADLINE.plusMillis(1));
        add("Открытая просроченная задача", DEADLINE);
        complete(add("Дедлайн ещё не наступил", AS_OF.plusMillis(1)), DEADLINE);
        complete(add("Задача без срока", null), DEADLINE);
        tasks.addFromTelegram("other-owner", 1, "Чужая просроченная задача", CREATED, DEADLINE);
        tasks.addFromTelegram(OWNER, ++updateId, "Добавлена позже с прошедшим сроком", AS_OF.plusMillis(1), DEADLINE);

        var snapshot = metrics.calculate(OWNER, AS_OF);

        assertThat(snapshot.dueTasks()).isEqualTo(4);
        assertThat(snapshot.completedOnTime()).isEqualTo(2);
        assertThat(snapshot.onTimeShare()).hasValue(0.5);
    }

    @Test
    void measuresFromTheFirstReminderForTasksWithBothTimestampsByTheCutoff() {
        Instant firstReminder = DEADLINE.plusSeconds(120);
        long reminded = add("Получила напоминание с задержкой", DEADLINE);
        tasks.markReminderSent(OWNER, reminded, firstReminder);
        tasks.markReminderSent(OWNER, reminded, firstReminder.plusSeconds(60));
        complete(reminded, firstReminder.plusMillis(300_250));

        long completedAtCutoff = add("Выполнена в момент среза", DEADLINE);
        tasks.markReminderSent(OWNER, completedAtCutoff, AS_OF.minusSeconds(30));
        complete(completedAtCutoff, AS_OF);

        long completedLater = add("Выполнена после среза", DEADLINE);
        tasks.markReminderSent(OWNER, completedLater, DEADLINE);
        complete(completedLater, AS_OF.plusMillis(1));

        long stillOpen = add("Открыта после напоминания", DEADLINE);
        tasks.markReminderSent(OWNER, stillOpen, DEADLINE);
        complete(add("Выполнена без напоминания", DEADLINE), CREATED);

        var snapshot = metrics.calculate(OWNER, AS_OF);

        assertThat(snapshot.reminderCompletions()).containsExactly(
                new TaskMetrics.ReminderCompletion(reminded, Duration.ofMillis(300_250)),
                new TaskMetrics.ReminderCompletion(completedAtCutoff, Duration.ofSeconds(30)));
    }

    @Test
    void distinguishesNoDueTasksFromZeroOnTimeCompletions() {
        add("Открытая задача", DEADLINE);

        var beforeDeadline = metrics.calculate(OWNER, DEADLINE.minusMillis(1));
        assertThat(beforeDeadline.dueTasks()).isZero();
        assertThat(beforeDeadline.onTimeShare()).isEmpty();

        var atDeadline = metrics.calculate(OWNER, DEADLINE);
        assertThat(atDeadline.dueTasks()).isEqualTo(1);
        assertThat(atDeadline.completedOnTime()).isZero();
        assertThat(atDeadline.onTimeShare()).hasValue(0.0);
    }

    private long add(String text, Instant dueAt) {
        return tasks.addFromTelegram(OWNER, ++updateId, text, CREATED, dueAt);
    }

    private void complete(long taskId, Instant completedAt) {
        tasks.completeFromTelegram(OWNER, taskId, ++updateId, completedAt);
    }
}
