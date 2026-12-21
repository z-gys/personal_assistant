package ru.zgys.personalassistant.brief;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.IntConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import ru.zgys.personalassistant.tasks.TaskStore;
import ru.zgys.personalassistant.telegram.TelegramApi;

@Component
final class BriefDelivery {
    private static final Logger LOG = LoggerFactory.getLogger(BriefDelivery.class);
    private static final String INCOMPLETE = "Не удалось доставить бриф полностью. Повторите /summary позже.";

    private final TaskStore tasks;
    private final BriefSources sources;
    private final BriefMailStore mailStore;
    private final TelegramApi api;
    private final Executor worker;

    BriefDelivery(TaskStore tasks, BriefSources sources, BriefMailStore mailStore, TelegramApi api,
            @Qualifier("telegramOperationWorkers") Executor worker) {
        this.tasks = tasks;
        this.sources = sources;
        this.mailStore = mailStore;
        this.api = api;
        this.worker = worker;
    }

    void manual(BriefRequest request) {
        // Capture task state before polling can process the next command.
        var snapshot = snapshot(request);
        if (!sources.configured()) {
            var result = snapshot.format(List.of());
            api.sendMessages(result.pages(), worker, INCOMPLETE);
            return;
        }
        worker.execute(() -> {
            try {
                var result = prepare(request, snapshot);
                api.sendMessages(result.pages(), worker, INCOMPLETE, pageAccepted(request, result));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
    }

    PreparedBrief prepareMorning(BriefRequest request) throws InterruptedException {
        return prepare(request, snapshot(request));
    }

    void sendMorning(BriefRequest request, PreparedBrief result, Runnable confirmed, Runnable failed) {
        api.sendMessages(result.pages(), worker, pageAccepted(request, result), confirmed, failed);
    }

    private Snapshot snapshot(BriefRequest request) {
        try {
            var brief = Brief.assemble(request.date(), request.at(), () -> request.scheduled()
                    ? tasks.openTasksAt(request.owner(), request.at()) : tasks.openTasks(request.owner()));
            return new Snapshot(brief, true);
        } catch (IllegalStateException ex) {
            LOG.warn("Не удалось получить открытые задачи для брифа.");
            return new Snapshot(new Brief(request.date(), List.of()), false);
        }
    }

    private PreparedBrief prepare(BriefRequest request, Snapshot snapshot) throws InterruptedException {
        return snapshot.format(sources.collect(snapshot.brief(), request));
    }

    private IntConsumer pageAccepted(BriefRequest request, PreparedBrief result) {
        return index -> {
            var ids = result.mailByPage().get(index);
            if (ids != null) {
                try {
                    mailStore.markShown(request.owner(), ids);
                } catch (IllegalStateException ex) {
                    LOG.warn("Не удалось сохранить подтверждение показа писем в брифе.");
                }
            }
        };
    }

    private record Snapshot(Brief brief, boolean tasksAvailable) {
        PreparedBrief format(List<BriefSources.Section> sections) {
            return PreparedBrief.format(brief, tasksAvailable, sections);
        }
    }
}
