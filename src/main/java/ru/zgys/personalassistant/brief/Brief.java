package ru.zgys.personalassistant.brief;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import ru.zgys.personalassistant.tasks.TaskStore.OpenTask;

public record Brief(LocalDate date, List<TaskLine> openTasks) {
    static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.ROOT);
    private static final DateTimeFormatter DEADLINE = DateTimeFormatter
            .ofPattern("dd.MM.uuuu 'в' HH:mm 'МСК'", Locale.ROOT).withZone(MOSCOW);

    public Brief {
        openTasks = List.copyOf(openTasks);
    }

    public static Brief assemble(LocalDate date, Instant asOf, Supplier<List<OpenTask>> taskSource) {
        var lines = taskSource.get().stream().map(task -> taskLine(task, asOf)).toList();
        return new Brief(date, lines);
    }

    public String heading() {
        return "Бриф на " + DATE.format(date);
    }

    private static TaskLine taskLine(OpenTask task, Instant asOf) {
        String text = "№" + task.id() + " " + task.text();
        Instant deadline = task.dueAt();
        if (deadline != null) {
            text += "\nДедлайн — " + DEADLINE.format(deadline) + (deadline.isBefore(asOf) ? " (просрочено)." : ".");
        }
        return new TaskLine(task.id(), text);
    }

    public record TaskLine(long taskId, String text) {}
}
