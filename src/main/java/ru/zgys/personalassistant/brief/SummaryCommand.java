package ru.zgys.personalassistant.brief;

import static ru.zgys.personalassistant.telegram.TelegramApi.MAX_MESSAGE_LENGTH;

import java.time.InstantSource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ru.zgys.personalassistant.tasks.CompleteTaskAction;
import ru.zgys.personalassistant.tasks.TaskStore;
import ru.zgys.personalassistant.telegram.TelegramApi;
import ru.zgys.personalassistant.telegram.TelegramApi.InlineButton;
import ru.zgys.personalassistant.telegram.TelegramApi.OutgoingMessage;
import ru.zgys.personalassistant.telegram.TelegramHandler;

@Configuration(proxyBeanMethods = false)
class SummaryCommand {
    private static final Logger LOG = LoggerFactory.getLogger(SummaryCommand.class);
    private static final Pattern ARGUMENT = Pattern.compile("\\S", Pattern.UNICODE_CHARACTER_CLASS);
    private static final String TASK_SEPARATOR = "\n\n";
    private static final int MAX_TASKS_PER_MESSAGE = 10;

    private final TaskStore tasks;
    private final TelegramApi api;
    private final InstantSource taskTime;
    private final Executor worker;

    SummaryCommand(TaskStore tasks, TelegramApi api, InstantSource taskTime,
            @Qualifier("telegramOperationWorkers") Executor worker) {
        this.tasks = tasks;
        this.api = api;
        this.taskTime = taskTime;
        this.worker = worker;
    }

    @Bean
    TelegramHandler summaryHandler() {
        return new TelegramHandler(new TelegramHandler.Route(TelegramHandler.Type.COMMAND, "summary"), this::show);
    }

    private void show(TelegramHandler.Request request, String argument) {
        if (ARGUMENT.matcher(argument).find()) {
            api.sendMessage("Отправьте /summary без аргументов.");
            return;
        }

        var now = taskTime.instant();
        var date = LocalDate.ofInstant(now, Brief.MOSCOW);
        Brief brief;
        try {
            brief = Brief.assemble(date, now, () -> tasks.openTasks(request.ownerId()));
        } catch (IllegalStateException ex) {
            LOG.warn("Не удалось получить открытые задачи для ручного брифа ({}).", ex.getClass().getSimpleName());
            api.sendMessage("Не удалось получить список задач. Попробуйте позже.");
            return;
        }
        api.sendMessages(messages(brief), worker, "Не удалось доставить бриф полностью. Повторите /summary позже.");
    }

    private static List<OutgoingMessage> messages(Brief brief) {
        if (brief.openTasks().isEmpty()) {
            return List.of(new OutgoingMessage(brief.heading() + "\n\nОткрытых задач нет.", List.of()));
        }

        String heading = brief.heading() + "\n\nОткрытые задачи";
        List<OutgoingMessage> messages = new ArrayList<>();
        StringBuilder text = new StringBuilder(heading);
        List<List<InlineButton>> keyboard = new ArrayList<>();
        for (var task : brief.openTasks()) {
            if (!keyboard.isEmpty() && (keyboard.size() == MAX_TASKS_PER_MESSAGE || !fits(text.length(), task))) {
                messages.add(new OutgoingMessage(text.toString(), keyboard));
                text.setLength(heading.length());
                keyboard.clear();
            }
            if (fits(heading.length(), task)) {
                text.append(TASK_SEPARATOR).append(task.text());
                keyboard.add(List.of(CompleteTaskAction.button(task.taskId())));
            } else {
                appendLongTask(messages, heading, task);
            }
        }
        if (!keyboard.isEmpty()) {
            messages.add(new OutgoingMessage(text.toString(), keyboard));
        }
        return messages;
    }

    private static boolean fits(int currentLength, Brief.TaskLine task) {
        return task.text().length() <= MAX_MESSAGE_LENGTH - currentLength - TASK_SEPARATOR.length();
    }

    private static void appendLongTask(List<OutgoingMessage> messages, String heading, Brief.TaskLine task) {
        String text = task.text();
        for (int start = 0; start < text.length(); ) {
            boolean first = start == 0;
            String prefix = (first ? heading : "Продолжение задачи №" + task.taskId()) + TASK_SEPARATOR;
            int end = start + Math.min(text.length() - start, MAX_MESSAGE_LENGTH - prefix.length());
            if (end < text.length() && Character.isSurrogatePair(text.charAt(end - 1), text.charAt(end))) {
                end--;
            }
            List<List<InlineButton>> keyboard = first ? List.of(List.of(CompleteTaskAction.button(task.taskId())))
                    : List.of();
            messages.add(new OutgoingMessage(prefix + text.substring(start, end), keyboard));
            start = end;
        }
    }
}
