package ru.zgys.personalassistant.telegram;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
public class TelegramApi {
    public static final int MAX_MESSAGE_LENGTH = 4096;
    private static final Logger LOG = LoggerFactory.getLogger(TelegramApi.class);
    private static final int DEFAULT_RETRY_SECONDS = 2;

    private final RestClient client;
    private final TelegramOwner owner;
    private final ObjectMapper objectMapper;
    private final LongSupplier nanoTime;
    private final ScheduledExecutorService timers;
    private long blockedUntil;

    TelegramApi(@Qualifier("telegramRestClient") RestClient client, TelegramOwner owner, ObjectMapper objectMapper,
            @Qualifier("telegramNanoTime") LongSupplier nanoTime,
            @Qualifier("telegramOperationTimers") ScheduledExecutorService timers) {
        this.client = client;
        this.owner = owner;
        this.objectMapper = objectMapper;
        this.nanoTime = nanoTime;
        this.timers = timers;
        this.blockedUntil = nanoTime.getAsLong();
    }

    String getUsername() {
        String username = call("getMe", Map.of()).path("username").textValue();
        if (username == null || username.isBlank()) {
            throw new RestClientException("В ответе getMe отсутствует имя бота.");
        }
        return username;
    }

    JsonNode getUpdates(Long offset) {
        Map<String, Object> request = new HashMap<>();
        request.put("timeout", 30);
        request.put("allowed_updates", List.of("message", "callback_query"));
        if (offset != null) {
            request.put("offset", offset);
        }
        JsonNode updates = call("getUpdates", request);
        if (!updates.isArray()) {
            throw new RestClientException("В ответе getUpdates отсутствует список обновлений.");
        }
        return updates;
    }

    public String ownerId() {
        return owner.id();
    }

    public void sendMessage(String text) {
        sendMessage(text, List.of());
    }

    public void sendMessage(String text, List<List<InlineButton>> keyboard) {
        sendMessage(text, keyboard, false, List.of());
    }

    public void sendMessages(List<OutgoingMessage> messages, Executor worker, String failureNotice) {
        sendMessages(messages, worker, failureNotice, index -> {});
    }

    public void sendMessages(List<OutgoingMessage> messages, Executor worker, String failureNotice,
            IntConsumer pageAccepted) {
        var delivery = new Delivery(List.copyOf(messages), worker, pageAccepted, () -> {},
                () -> deliver(List.of(new OutgoingMessage(failureNotice, List.of())), worker, () -> {}));
        worker.execute(() -> deliver(delivery, 0));
    }

    public void sendMessages(List<OutgoingMessage> messages, Executor worker, IntConsumer pageAccepted,
            Runnable accepted, Runnable failed) {
        var delivery = new Delivery(List.copyOf(messages), worker, pageAccepted, accepted, failed);
        worker.execute(() -> deliver(delivery, 0));
    }

    void deliver(List<OutgoingMessage> messages, Executor worker, Runnable accepted) {
        deliver(new Delivery(messages, worker, index -> {}, accepted, () -> {}), 0);
    }

    private record Delivery(List<OutgoingMessage> pages, Executor worker, IntConsumer pageAccepted,
            Runnable accepted, Runnable failed) {}

    private void deliver(Delivery delivery, int from) {
        for (int i = from; i < delivery.pages().size(); i++) {
            long delay = deliveryDelayNanos();
            if (delay > 0) {
                resumeAfter(delay, delivery, i);
                return;
            }
            OutgoingMessage message = delivery.pages().get(i);
            try {
                sendMessage(message.text(), message.keyboard(), message.disableLinkPreview(), message.entities());
            } catch (HttpClientErrorException.TooManyRequests ex) {
                resumeAfter(deliveryDelayNanos(), delivery, i);
                return;
            } catch (RestClientException ex) {
                LOG.warn("Telegram не подтвердил доставку сообщения ({}).", ex.getClass().getSimpleName());
                delivery.failed().run();
                return;
            }
            delivery.pageAccepted().accept(i);
        }
        delivery.accepted().run();
    }

    private void resumeAfter(long delay, Delivery delivery, int from) {
        timers.schedule(() -> delivery.worker().execute(() -> deliver(delivery, from)), delay, NANOSECONDS);
    }

    public synchronized long deliveryDelayNanos() {
        return Math.max(0, blockedUntil - nanoTime.getAsLong());
    }

    private synchronized void deferDelivery(int seconds) {
        long now = nanoTime.getAsLong();
        blockedUntil = now + Math.max(blockedUntil - now, SECONDS.toNanos(seconds));
    }

    private int retryAfter(HttpClientErrorException.TooManyRequests error) {
        try {
            JsonNode body = objectMapper.readTree(error.getResponseBodyAsByteArray());
            if (body != null) {
                JsonNode seconds = body.at("/parameters/retry_after");
                if (seconds.isIntegralNumber() && seconds.canConvertToInt() && seconds.intValue() > 0) {
                    return seconds.intValue();
                }
            }
        } catch (IOException ex) {
            // При отсутствии читаемого параметра используем обычную паузу опроса.
        }
        return DEFAULT_RETRY_SECONDS;
    }

    void sendMessage(String text, List<List<InlineButton>> keyboard, boolean disableLinkPreview,
            List<MessageEntity> entities) {
        Map<String, Object> request = new HashMap<>();
        request.put("chat_id", owner.chatId());
        request.put("text", text);
        if (!keyboard.isEmpty()) {
            request.put("reply_markup", Map.of("inline_keyboard", keyboard));
        }
        if (disableLinkPreview) {
            request.put("link_preview_options", Map.of("is_disabled", true));
        }
        if (!entities.isEmpty()) {
            request.put("entities", entities);
        }
        try {
            call("sendMessage", request);
        } catch (HttpClientErrorException.TooManyRequests ex) {
            deferDelivery(retryAfter(ex));
            throw ex;
        }
    }

    void answerCallback(String callbackId, String text) {
        Map<String, Object> request = new HashMap<>();
        request.put("callback_query_id", callbackId);
        if (text != null) {
            request.put("text", text);
        }
        call("answerCallbackQuery", request);
    }

    private JsonNode call(String method, Map<String, Object> request) {
        byte[] body;
        try {
            body = objectMapper.writeValueAsBytes(request);
        } catch (JsonProcessingException ex) {
            throw new RestClientException("Не удалось подготовить запрос к Telegram.");
        }
        JsonNode response = client.post()
                .uri(builder -> builder.pathSegment(method).build())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class);
        if (response == null || !response.path("ok").isBoolean()
                || !response.path("ok").booleanValue() || !response.hasNonNull("result")) {
            throw new RestClientException("Некорректный ответ Telegram Bot API.");
        }
        return response.get("result");
    }

    public record InlineButton(String text, @JsonProperty("callback_data") String callbackData) {}

    public record OutgoingMessage(String text, List<List<InlineButton>> keyboard,
            boolean disableLinkPreview, List<MessageEntity> entities) {
        public OutgoingMessage(String text, List<List<InlineButton>> keyboard) {
            this(text, keyboard, false, List.of());
        }

        public OutgoingMessage {
            keyboard = keyboard.stream().map(List::copyOf).toList();
            entities = List.copyOf(entities);
        }
    }

    public record MessageEntity(String type, int offset, int length) {}
}
