package ru.zgys.personalassistant.telegram;

import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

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

    TelegramApi(@Qualifier("telegramRestClient") RestClient client, TelegramOwner owner, ObjectMapper objectMapper) {
        this.client = client;
        this.owner = owner;
        this.objectMapper = objectMapper;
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

    public void sendMessages(List<OutgoingMessage> messages, Executor worker) {
        sendRemaining(List.copyOf(messages), 0, worker);
    }

    private void sendRemaining(List<OutgoingMessage> messages, int from, Executor worker) {
        for (int i = from; i < messages.size(); i++) {
            OutgoingMessage message = messages.get(i);
            try {
                sendMessage(message.text(), message.keyboard());
            } catch (HttpClientErrorException.TooManyRequests ex) {
                int current = i;
                CompletableFuture.delayedExecutor(retryAfter(ex), SECONDS, worker)
                        .execute(() -> resumeDelivery(messages, current, worker));
                return;
            }
        }
    }

    private void resumeDelivery(List<OutgoingMessage> messages, int from, Executor worker) {
        try {
            sendRemaining(messages, from, worker);
        } catch (RestClientException ex) {
            LOG.warn("Не удалось продолжить отправку сообщений Telegram ({}).", ex.getClass().getSimpleName());
        }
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
        call("sendMessage", request);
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

    public record OutgoingMessage(String text, List<List<InlineButton>> keyboard) {
        public OutgoingMessage {
            keyboard = keyboard.stream().map(List::copyOf).toList();
        }
    }

    public record MessageEntity(String type, int offset, int length) {}
}
