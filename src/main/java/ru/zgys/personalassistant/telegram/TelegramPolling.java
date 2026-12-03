package ru.zgys.personalassistant.telegram;

import java.util.function.LongSupplier;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

@Component
class TelegramPolling implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(TelegramPolling.class);

    private final TelegramApi api;
    private final TelegramRouter router;
    private final LongSupplier nanoTime;
    private volatile Thread worker;

    TelegramPolling(TelegramApi api, TelegramRouter router, @Qualifier("telegramNanoTime") LongSupplier nanoTime) {
        this.api = api;
        this.router = router;
        this.nanoTime = nanoTime;
    }

    @Override
    public synchronized void start() {
        if (!isRunning()) {
            worker = new Thread(this::poll, "telegram-polling");
            worker.start();
        }
    }

    @Override
    public synchronized void stop() {
        Thread thread = worker;
        if (thread != null) {
            worker = null;
            thread.interrupt();
            try {
                thread.join(5000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        Thread thread = worker;
        return thread != null && thread.isAlive();
    }

    private void poll() {
        Thread current = Thread.currentThread();
        String username = null;
        Long offset = null;
        while (worker == current && !current.isInterrupted()) {
            try {
                if (username == null) {
                    username = api.getUsername();
                    LOG.info("Опрос Telegram запущен.");
                }
                JsonNode updates = api.getUpdates(offset);
                long receivedAt = nanoTime.getAsLong();
                // Успешный запрос подтвердил предыдущий пакет. Пустой ответ позволяет
                // снова опрашивать без offset, включая смену ряда ID после длительного простоя.
                if (updates.isEmpty()) {
                    offset = null;
                }
                for (JsonNode update : updates) {
                    if (worker != current || current.isInterrupted()) {
                        return;
                    }
                    JsonNode id = update.path("update_id");
                    if (id.isIntegralNumber() && id.canConvertToInt() && id.intValue() > 0) {
                        long updateId = id.longValue();
                        router.route(update, updateId, username, receivedAt);
                        offset = updateId + 1;
                    }
                }
            } catch (RuntimeException ex) {
                if (worker != current || current.isInterrupted()) {
                    return;
                }
                // Текст исключения HTTP-клиента может содержать URL с токеном.
                String failure = ex instanceof RestClientResponseException response
                        ? "HTTP " + response.getStatusCode().value()
                        : ex.getClass().getSimpleName();
                LOG.warn("Сбой обработки обновлений Telegram ({}). Повтор через 2 секунды.", failure);
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException interrupted) {
                    current.interrupt();
                }
            }
        }
    }
}
