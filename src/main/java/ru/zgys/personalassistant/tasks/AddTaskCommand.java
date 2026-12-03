package ru.zgys.personalassistant.tasks;

import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ru.zgys.personalassistant.telegram.TelegramApi;
import ru.zgys.personalassistant.telegram.TelegramHandler;

@Configuration(proxyBeanMethods = false)
class AddTaskCommand {
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final LocalTime DEFAULT_DUE_TIME = LocalTime.of(18, 0);
    private static final Pattern EDGE_WHITESPACE = Pattern.compile("\\A\\s+|\\s+\\z",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern DUE_MARKER = Pattern.compile("(?<!\\S)--due(?!\\S)",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern DEADLINE = Pattern.compile("([0-9]{4}-[0-9]{2}-[0-9]{2})(?:\\s+([0-9]{2}:[0-9]{2}))?",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final DateTimeFormatter DUE_IN_REPLY = DateTimeFormatter
            .ofPattern("dd.MM.uuuu 'в' HH:mm 'МСК'", Locale.ROOT).withZone(MOSCOW);

    private final TaskStore tasks;
    private final TelegramApi api;
    private final InstantSource taskTime;

    AddTaskCommand(TaskStore tasks, TelegramApi api, InstantSource taskTime) {
        this.tasks = tasks;
        this.api = api;
        this.taskTime = taskTime;
    }

    @Bean
    TelegramHandler addTaskHandler() {
        return new TelegramHandler(new TelegramHandler.Route(TelegramHandler.Type.COMMAND, "add_task"), this::add);
    }

    private void add(TelegramHandler.Request request, String argument) {
        Matcher marker = DUE_MARKER.matcher(argument);
        boolean hasDue = marker.find();
        String text = EDGE_WHITESPACE.matcher(hasDue ? argument.substring(0, marker.start()) : argument)
                .replaceAll("");
        if (text.isEmpty()) {
            api.sendMessage("Напишите текст задачи после /add_task.");
            return;
        }

        Instant dueAt = null;
        if (hasDue) {
            String value = EDGE_WHITESPACE.matcher(argument.substring(marker.end())).replaceAll("");
            try {
                dueAt = parseDeadline(value);
            } catch (DateTimeParseException ex) {
                api.sendMessage("Проверьте дедлайн. Например, --due 2026-12-01 или --due 2026-12-01 14:30 (МСК).");
                return;
            }
        }

        long taskId = tasks.addFromTelegram(request.ownerId(), request.updateId(), text, taskTime.instant(), dueAt);
        String suffix = dueAt == null ? "" : " Дедлайн — " + DUE_IN_REPLY.format(dueAt) + ".";
        String reply = "Добавил задачу „" + text + "“." + suffix;
        api.sendMessage(reply.length() <= TelegramApi.MAX_MESSAGE_LENGTH ? reply : "Добавил задачу." + suffix,
                List.of(List.of(CompleteTaskAction.button(taskId))));
    }

    private Instant parseDeadline(String value) {
        Matcher deadline = DEADLINE.matcher(value);
        if (!deadline.matches()) {
            throw new DateTimeParseException("Неверный формат дедлайна.", value, 0);
        }
        LocalDate date = LocalDate.parse(deadline.group(1));
        String time = deadline.group(2);
        return date.atTime(time == null ? DEFAULT_DUE_TIME : LocalTime.parse(time)).atZone(MOSCOW).toInstant();
    }
}
