package ru.zgys.personalassistant.brief;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import ru.zgys.personalassistant.tasks.TaskStore.OpenTask;

public record Brief(LocalDate date, List<TaskLine> openTasks) {
    static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.ROOT);
    private static final DateTimeFormatter DEADLINE = DateTimeFormatter
            .ofPattern("dd.MM.uuuu 'в' HH:mm 'МСК'", Locale.ROOT).withZone(MOSCOW);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter EARLIER_START = DateTimeFormatter
            .ofPattern("dd.MM 'в' HH:mm", Locale.ROOT);
    private static final Pattern TITLE_WHITESPACE = Pattern.compile("[\\s\\p{Cntrl}]+", Pattern.UNICODE_CHARACTER_CLASS);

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

    String meetingLines(List<CalDavCalendar.Meeting> meetings, Map<Integer, MeetingPreparation.Note> notes) {
        if (meetings.isEmpty()) {
            return "Нерегулярных встреч нет.";
        }
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < meetings.size(); i++) {
            lines.add(meetingLine(meetings.get(i)));
            var note = notes.get(i + 1);
            if (note != null) {
                lines.add((note.preparation() ? "Подготовка — " : "Кратко — ") + note.text());
            }
        }
        if (notes.isEmpty() && meetings.stream().anyMatch(CalDavCalendar.Meeting::hasDescription)) {
            lines.add("\nПодсказки к встречам недоступны.");
        }
        return String.join("\n", lines);
    }

    record SectionLine(String text, Long mailId) {
        static List<SectionLine> plain(String text) {
            return List.of(new SectionLine(text, null));
        }
    }

    private String meetingLine(CalDavCalendar.Meeting meeting) {
        var start = meeting.start().atZone(MOSCOW);
        String time = meeting.allDay() ? "Весь день"
                : (date.equals(start.toLocalDate()) ? TIME : EARLIER_START).format(start);
        String title = TITLE_WHITESPACE.matcher(meeting.title()).replaceAll(" ").strip();
        return time + " — " + (title.isEmpty() ? "Встреча без названия" : title);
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
