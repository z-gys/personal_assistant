package ru.zgys.personalassistant.tasks;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;

import org.springframework.stereotype.Component;

@Component
public class TaskMetrics {
    private final TaskStore tasks;

    TaskMetrics(TaskStore tasks) {
        this.tasks = tasks;
    }

    /** Рассчитывает метрики владельца по состоянию на указанный момент включительно. */
    public Snapshot calculate(String ownerId, Instant asOf) {
        long dueTasks = 0;
        long completedOnTime = 0;
        List<ReminderCompletion> reminderCompletions = new ArrayList<>();
        for (var timing : tasks.executionTimings(ownerId, asOf)) {
            Instant dueAt = timing.dueAt();
            Instant completedAt = timing.completedAt();
            if (dueAt != null && !dueAt.isAfter(asOf)) {
                dueTasks++;
                if (completedAt != null && !completedAt.isAfter(dueAt)) {
                    completedOnTime++;
                }
            }
            Instant remindedAt = timing.firstRemindedAt();
            if (remindedAt != null && completedAt != null && !remindedAt.isAfter(asOf) && !completedAt.isAfter(asOf)) {
                reminderCompletions.add(new ReminderCompletion(timing.taskId(), Duration.between(remindedAt, completedAt)));
            }
        }
        return new Snapshot(dueTasks, completedOnTime, reminderCompletions);
    }

    public record Snapshot(long dueTasks, long completedOnTime, List<ReminderCompletion> reminderCompletions) {
        public Snapshot {
            reminderCompletions = List.copyOf(reminderCompletions);
        }

        public OptionalDouble onTimeShare() {
            return dueTasks == 0 ? OptionalDouble.empty() : OptionalDouble.of((double) completedOnTime / dueTasks);
        }
    }

    public record ReminderCompletion(long taskId, Duration elapsed) {}
}
