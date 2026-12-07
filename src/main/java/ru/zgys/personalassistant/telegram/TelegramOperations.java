package ru.zgys.personalassistant.telegram;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

@Component
class TelegramOperations {
    private static final Logger LOG = LoggerFactory.getLogger(TelegramOperations.class);
    private static final long CONFIRMATION_LIMIT = Duration.ofSeconds(1).toNanos();
    private static final String PROGRESS = "Ещё работаю над запросом.";
    private static final String TIMEOUT = "Не удалось получить результат вовремя. Попробуйте ещё раз.";
    private static final String FAILURE = "Не удалось выполнить запрос. Попробуйте позже.";

    private final TelegramApi api;
    private final Map<TelegramOperation.Command, TelegramOperation> operations;
    private final Map<String, TelegramOperation.Callback> callbacks;
    private final LongSupplier nanoTime;
    private final ExecutorService workers;
    private final ScheduledExecutorService timers;
    private final long progressInterval;
    private final long askTimeout;
    private final long linkTimeout;

    TelegramOperations(TelegramApi api, List<TelegramOperation> operations, List<TelegramOperation.Callback> callbacks,
            @Qualifier("telegramNanoTime") LongSupplier nanoTime,
            @Qualifier("telegramOperationWorkers") ExecutorService workers,
            @Qualifier("telegramOperationTimers") ScheduledExecutorService timers,
            @Value("${telegram.operations.progress-interval:PT30S}") Duration progressInterval,
            @Value("${telegram.operations.ask-timeout:PT2M30S}") Duration askTimeout,
            @Value("${telegram.operations.link-timeout:PT5M}") Duration linkTimeout) {
        this.api = api;
        this.operations = operations.stream().collect(
                Collectors.toUnmodifiableMap(TelegramOperation::command, Function.identity()));
        this.callbacks = callbacks.stream().collect(
                Collectors.toUnmodifiableMap(TelegramOperation.Callback::action, Function.identity()));
        this.nanoTime = nanoTime;
        this.workers = workers;
        this.timers = timers;
        this.progressInterval = positiveNanos(progressInterval, "progress-interval");
        this.askTimeout = positiveNanos(askTimeout, "ask-timeout");
        this.linkTimeout = positiveNanos(linkTimeout, "link-timeout");
    }

    TelegramOperation.Callback callback(String action) {
        return callbacks.get(action);
    }

    void startLinkCallback(TelegramOperation.Callback callback, TelegramHandler.Request request, String argument,
            long startedAt) {
        new Attempt(startedAt, linkTimeout, () -> callback.prepare().apply(request, argument)).start();
    }

    boolean dispatch(String route, TelegramHandler.Request request, String argument, long receivedAt) {
        TelegramOperation.Command command = TelegramOperation.Command.forRoute(route);
        if (command == null) {
            return false;
        }
        if (!command.accepts(argument)) {
            api.sendMessage(command.invalidArgument);
            return true;
        }
        workers.execute(() -> confirm(command, request, argument, receivedAt));
        return true;
    }

    private void confirm(TelegramOperation.Command command, TelegramHandler.Request request, String argument,
            long receivedAt) {
        api.deliver(List.of(new TelegramApi.OutgoingMessage(command.confirmation, List.of())), workers,
                () -> confirmed(command, request, argument, receivedAt));
    }

    private void confirmed(TelegramOperation.Command command, TelegramHandler.Request request, String argument,
            long receivedAt) {
        long confirmedAt = nanoTime.getAsLong();
        long latency = confirmedAt - receivedAt;
        if (latency > CONFIRMATION_LIMIT) {
            LOG.warn("Подтверждение /{} превысило 1000 мс ({} нс).", command.route, latency);
        }

        TelegramOperation operation = operations.get(command);
        if (operation == null) {
            notifyUser(new TelegramOperation.Reply("Сценарий пока недоступен."));
            return;
        }
        long timeout = command == TelegramOperation.Command.ASK ? askTimeout : linkTimeout;
        new Attempt(confirmedAt, timeout, () -> operation.prepare().apply(request, argument)).start();
    }

    private void notifyUser(TelegramOperation.Reply reply) {
        var pages = new ArrayList<TelegramApi.OutgoingMessage>();
        pages.add(new TelegramApi.OutgoingMessage(reply.text(), reply.keyboard(), reply.disableLinkPreview(), reply.entities()));
        for (String text : reply.additionalMessages()) {
            pages.add(new TelegramApi.OutgoingMessage(text, List.of(), reply.disableLinkPreview(), List.of()));
        }
        api.deliver(pages, workers, () -> {});
    }

    private static long positiveNanos(Duration value, String name) {
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("telegram.operations." + name + " должно быть больше нуля.");
        }
        return value.toNanos();
    }

    private class Attempt {
        private final long startedAt;
        private final long timeout;
        private final FutureTask<Void> preparation;
        private final ReentrantLock delivery = new ReentrantLock();
        private boolean finished;
        private boolean publicationStarted;
        private ScheduledFuture<?> deadlineTimer;
        private ScheduledFuture<?> progressTimer;

        Attempt(long startedAt, long timeout, Supplier<TelegramOperation.PreparedResult> prepare) {
            this.startedAt = startedAt;
            this.timeout = timeout;
            preparation = new FutureTask<>(() -> prepareAndPublish(prepare), null);
        }

        void start() {
            synchronized (this) {
                deadlineTimer = timers.schedule(() -> expire(true), remaining(), NANOSECONDS);
                scheduleProgress();
            }
            workers.execute(preparation);
        }

        private long remaining() {
            return timeout - (nanoTime.getAsLong() - startedAt);
        }

        private synchronized void scheduleProgress() {
            if (finished) {
                return;
            }
            long elapsed = nanoTime.getAsLong() - startedAt;
            long delay = progressInterval - elapsed % progressInterval;
            if (delay < timeout - elapsed) {
                progressTimer = timers.schedule(() -> workers.execute(this::reportProgress), delay, NANOSECONDS);
            }
        }

        private void reportProgress() {
            delivery.lock();
            try {
                synchronized (this) {
                    if (finished || remaining() <= 0) {
                        return;
                    }
                }
                if (api.deliveryDelayNanos() == 0) {
                    try {
                        api.sendMessage(PROGRESS);
                    } catch (RestClientException ex) {
                        LOG.debug("Telegram не подтвердил отправку сообщения о ходе операции.");
                    }
                }
            } finally {
                delivery.unlock();
            }
            scheduleProgress();
        }

        private void expire(boolean interruptPreparation) {
            if (finish()) {
                if (interruptPreparation) {
                    preparation.cancel(true);
                }
                workers.execute(() -> {
                    delivery.lock();
                    try {
                        notifyUser(new TelegramOperation.Reply(TIMEOUT));
                    } finally {
                        delivery.unlock();
                    }
                });
            }
        }

        private void prepareAndPublish(Supplier<TelegramOperation.PreparedResult> prepare) {
            if (remaining() <= 0) {
                expire(false);
                return;
            }
            TelegramOperation.Reply reply;
            try {
                reply = run(prepare);
            } catch (PublicationExpired ex) {
                expire(false);
                return;
            }

            delivery.lock();
            try {
                notifyUser(reply);
            } finally {
                delivery.unlock();
            }
        }

        private TelegramOperation.Reply run(Supplier<TelegramOperation.PreparedResult> prepare) {
            try {
                TelegramOperation.Reply reply = Objects.requireNonNull(prepare.get().publish(this::beginPublication));
                beginPublication();
                return reply;
            } catch (PublicationExpired ex) {
                throw ex;
            } catch (RuntimeException ex) {
                beginPublication();
                LOG.warn("Не удалось обработать операцию Telegram ({}).", ex.getClass().getSimpleName());
                return new TelegramOperation.Reply(FAILURE);
            }
        }

        private void beginPublication() {
            delivery.lock();
            try {
                synchronized (this) {
                    if (publicationStarted) {
                        return;
                    }
                    // Дедлайн действует и при задержке таймера до начала записи или отправки ответа.
                    if (finished || remaining() <= 0) {
                        throw new PublicationExpired();
                    }
                    finish();
                    publicationStarted = true;
                }
            } finally {
                delivery.unlock();
            }
        }

        private synchronized boolean finish() {
            if (finished) {
                return false;
            }
            finished = true;
            deadlineTimer.cancel(false);
            if (progressTimer != null) {
                progressTimer.cancel(false);
            }
            return true;
        }
    }

    private static final class PublicationExpired extends RuntimeException {}
}
