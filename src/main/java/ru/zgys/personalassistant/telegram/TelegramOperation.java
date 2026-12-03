package ru.zgys.personalassistant.telegram;

import java.net.MalformedURLException;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

import ru.zgys.personalassistant.http.HttpLink;

public record TelegramOperation(Command command,
        BiFunction<TelegramHandler.Request, String, PreparedResult> prepare) {

    public enum Command {
        ASK("ask", "Сейчас поищу.", "Напишите вопрос после /ask."),
        SAVE_TOOL("save_tool", "Посмотрю, что это за инструмент.", invalidLink("save_tool", "tool")),
        SAVE_ARTICLE("save_article", "Сейчас прочитаю статью.", invalidLink("save_article", "article"));

        private static final Map<String, Command> BY_ROUTE = Arrays.stream(values()).collect(
                Collectors.toUnmodifiableMap(command -> command.route, Function.identity()));

        final String route;
        final String confirmation;
        final String invalidArgument;

        Command(String route, String confirmation, String invalidArgument) {
            this.route = route;
            this.confirmation = confirmation;
            this.invalidArgument = invalidArgument;
        }

        static Command forRoute(String route) {
            return BY_ROUTE.get(route);
        }

        boolean accepts(String argument) {
            if (this == ASK) {
                return !argument.isBlank();
            }
            try {
                if (this == SAVE_TOOL) {
                    HttpLink.normalize(argument);
                    return true;
                }
                URI uri = URI.create(argument);
                return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                        && !uri.toURL().getHost().isEmpty();
            } catch (IllegalArgumentException | MalformedURLException ex) {
                return false;
            }
        }

        private static String invalidLink(String route, String example) {
            return "Отправьте одну ссылку с http:// или https:// в начале. Например, /"
                    + route + " https://example.org/" + example;
        }
    }

    /**
     * Подготовка только читает данные. Здесь выполняется короткая запись подготовленного результата,
     * если она нужна, и возвращается ответ для Telegram.
     */
    @FunctionalInterface
    public interface PreparedResult {
        Reply publish();
    }

    public record Reply(String text, List<List<TelegramApi.InlineButton>> keyboard,
            List<String> additionalMessages, boolean disableLinkPreview, List<TelegramApi.MessageEntity> entities) {
        public Reply {
            additionalMessages = List.copyOf(additionalMessages);
            entities = List.copyOf(entities);
        }

        public Reply(String text, List<List<TelegramApi.InlineButton>> keyboard) {
            this(text, keyboard, List.of(), false, List.of());
        }

        public Reply(String text) {
            this(text, List.of());
        }
    }
}
