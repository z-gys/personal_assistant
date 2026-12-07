package ru.zgys.personalassistant.telegram;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

@Component
class TelegramRouter {
    private static final Logger LOG = LoggerFactory.getLogger(TelegramRouter.class);
    private static final Pattern COMMAND = Pattern.compile(
            "/([a-z_]+)(?:@([A-Za-z0-9_]+))?(?=\\s|\\z)", Pattern.UNICODE_CHARACTER_CLASS);

    private final TelegramOwner owner;
    private final OwnerChatBinding binding;
    private final TelegramApi api;
    private final Map<TelegramHandler.Route, TelegramHandler> handlers;
    private final TelegramOperations operations;

    TelegramRouter(TelegramOwner owner, TelegramApi api, List<TelegramHandler> handlers,
            TelegramOperations operations, OwnerChatBinding binding) {
        this.owner = owner;
        this.binding = binding;
        this.api = api;
        this.handlers = handlers.stream().collect(
                Collectors.toUnmodifiableMap(TelegramHandler::route, Function.identity()));
        this.operations = operations;
    }

    void route(JsonNode update, long updateId, String botUsername, long receivedAt) {
        JsonNode message = update.path("message");
        if (isOwnerChat(message.path("from"), message.path("chat"))) {
            binding.confirm();
            routeCommand(message.path("text").textValue(), updateId, botUsername, receivedAt);
            return;
        }

        JsonNode callback = update.path("callback_query");
        if (isOwnerChat(callback.path("from"), callback.path("message").path("chat"))) {
            binding.confirm();
            routeCallback(callback, updateId, receivedAt);
        }
    }

    private boolean isOwnerChat(JsonNode sender, JsonNode chat) {
        return "private".equals(chat.path("type").textValue())
                && matchesId(sender.path("id"), owner.userId())
                && matchesId(chat.path("id"), owner.chatId());
    }

    private boolean matchesId(JsonNode value, long expected) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() == expected;
    }

    private void routeCommand(String text, long updateId, String botUsername, long receivedAt) {
        if (text == null) {
            return;
        }
        Matcher matcher = COMMAND.matcher(text);
        if (!matcher.lookingAt()) {
            return;
        }
        String addressee = matcher.group(2);
        if (addressee != null && !botUsername.equalsIgnoreCase(addressee)) {
            return;
        }
        String name = matcher.group(1);
        String argument = text.substring(matcher.end()).strip();
        TelegramHandler.Request request = request(updateId);
        if (operations.dispatch(name, request, argument, receivedAt)) {
            return;
        }
        TelegramHandler handler = handlers.get(new TelegramHandler.Route(TelegramHandler.Type.COMMAND, name));
        if (handler != null) {
            handler.handle().accept(request, argument);
        }
    }

    private void routeCallback(JsonNode callback, long updateId, long receivedAt) {
        String callbackId = callback.path("id").textValue();
        if (callbackId == null || callbackId.isEmpty()) {
            return;
        }
        String data = callback.path("data").asText("");
        int separator = data.indexOf(':');
        String action = separator < 0 ? data : data.substring(0, separator);
        TelegramHandler handler = handlers.get(
                new TelegramHandler.Route(TelegramHandler.Type.CALLBACK, action));
        TelegramOperation.Callback operation = operations.callback(action);
        try {
            api.answerCallback(callbackId,
                    handler == null && operation == null ? "Это действие больше недоступно." : null);
        } catch (RestClientException ex) {
            if (Thread.currentThread().isInterrupted()) {
                throw ex;
            }
            // Повторно доставленное действие может прийти после истечения срока ответа на кнопку.
            LOG.warn("Telegram не подтвердил ответ на нажатие кнопки.");
        }
        String argument = separator < 0 ? "" : data.substring(separator + 1);
        if (operation != null) {
            operations.startLinkCallback(operation, request(updateId), argument, receivedAt);
        } else if (handler != null) {
            handler.handle().accept(request(updateId), argument);
        }
    }

    private TelegramHandler.Request request(long updateId) {
        return new TelegramHandler.Request(owner.id(), updateId);
    }
}
