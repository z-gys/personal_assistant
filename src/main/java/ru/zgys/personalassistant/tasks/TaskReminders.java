package ru.zgys.personalassistant.tasks;

import java.time.Instant;
import java.time.InstantSource;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import ru.zgys.personalassistant.telegram.OwnerChatBinding;
import ru.zgys.personalassistant.telegram.TelegramApi;

@Component
public class TaskReminders {
    private static final Logger LOG = LoggerFactory.getLogger(TaskReminders.class);

    private final TaskStore tasks;
    private final TelegramApi api;
    private final InstantSource taskTime;
    private final OwnerChatBinding chat;
    private Confirmation pendingConfirmation;

    TaskReminders(TaskStore tasks, TelegramApi api, InstantSource taskTime, OwnerChatBinding chat) {
        this.tasks = tasks;
        this.api = api;
        this.taskTime = taskTime;
        this.chat = chat;
    }

    @Scheduled(fixedDelay = 1000, scheduler = "taskReminderScheduler")
    public synchronized void sendDueReminders() {
        String ownerId = api.ownerId();
        saveConfirmation(ownerId);
        if (!chat.verified() || api.deliveryDelayNanos() > 0) {
            return;
        }
        for (var reminder : tasks.dueReminders(ownerId, taskTime.instant())) {
            long taskId = reminder.taskId();
            String title = "Наступил срок задачи №" + taskId + ".";
            String message = title + "\n" + reminder.text();
            Instant sentAt = taskTime.instant();
            if (!tasks.isAwaitingReminder(ownerId, taskId)) {
                continue;
            }
            try {
                api.sendMessage(message.length() <= TelegramApi.MAX_MESSAGE_LENGTH ? message : title,
                        List.of(List.of(CompleteTaskAction.button(taskId))));
            } catch (RestClientException ex) {
                LOG.warn("Не удалось подтвердить отправку напоминания для задачи №{}.", taskId);
                if (api.deliveryDelayNanos() > 0) {
                    return;
                }
                continue;
            }
            pendingConfirmation = new Confirmation(taskId, sentAt);
            saveConfirmation(ownerId);
        }
    }

    private void saveConfirmation(String ownerId) {
        if (pendingConfirmation != null) {
            tasks.markReminderSent(ownerId, pendingConfirmation.taskId(), pendingConfirmation.sentAt());
            pendingConfirmation = null;
        }
    }

    private record Confirmation(long taskId, Instant sentAt) {}
}
