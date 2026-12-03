package ru.zgys.personalassistant.tasks;

import java.time.InstantSource;
import java.util.regex.Pattern;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ru.zgys.personalassistant.telegram.TelegramApi;
import ru.zgys.personalassistant.telegram.TelegramHandler;

@Configuration(proxyBeanMethods = false)
public class CompleteTaskAction {
    private static final String ACTION = "complete_task";
    private static final Pattern TASK_ID = Pattern.compile("[1-9][0-9]{0,18}");

    @Bean
    TelegramHandler completeTaskHandler(TaskStore tasks, TelegramApi api, InstantSource taskTime) {
        return new TelegramHandler(new TelegramHandler.Route(TelegramHandler.Type.CALLBACK, ACTION),
                (request, argument) -> {
                    long taskId = parseTaskId(argument);
                    TaskStore.Completion outcome = taskId == 0 ? TaskStore.Completion.UNAVAILABLE
                            : tasks.completeFromTelegram(request.ownerId(), taskId, request.updateId(),
                                    taskTime.instant());
                    api.sendMessage(switch (outcome) {
                        case COMPLETED -> "Задача выполнена.";
                        case ALREADY_COMPLETED -> "Задача уже выполнена.";
                        case UNAVAILABLE -> "Задача недоступна.";
                    });
                });
    }

    public static TelegramApi.InlineButton button(long taskId) {
        return new TelegramApi.InlineButton("Закрыть №" + taskId, ACTION + ":" + taskId);
    }

    private static long parseTaskId(String argument) {
        if (TASK_ID.matcher(argument).matches()) {
            try {
                return Long.parseLong(argument);
            } catch (NumberFormatException ex) {
                return 0;
            }
        }
        return 0;
    }
}
