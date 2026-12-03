package ru.zgys.personalassistant.telegram;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

import ru.zgys.personalassistant.http.HttpLink;

public record TelegramOperation(Command command,
        BiFunction<TelegramHandler.Request, String, PreparedResult> prepare) {

    public record Callback(String action, BiFunction<TelegramHandler.Request, String, PreparedResult> prepare) {}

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
                HttpLink.normalize(argument);
                return true;
            } catch (IllegalArgumentException ex) {
                return false;
            }
        }

        private static String invalidLink(String route, String example) {
            return "Отправьте одну ссылку с http:// или https:// в начале. Например, /"
                    + route + " https://example.org/" + example;
        }
    }

    /**
     * Подготовка читает данные. Результат при необходимости публикуется и формирует ответ для Telegram.
     */
    @FunctionalInterface
    public interface PreparedResult {
        Reply publish();

        default Reply publish(Runnable beforeWrite) {
            beforeWrite.run();
            return publish();
        }

        /**
         * Пока действует дедлайн, сценарий может перепроверить данные и подготовить результат.
         * Перед публикацией заметки или изменением SQLite сценарий вызывает beforeWrite.
         */
        static PreparedResult guarded(Function<Runnable, Reply> action) {
            return new PreparedResult() {
                @Override
                public Reply publish() {
                    return action.apply(() -> {});
                }

                @Override
                public Reply publish(Runnable beforeWrite) {
                    return action.apply(beforeWrite);
                }
            };
        }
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
