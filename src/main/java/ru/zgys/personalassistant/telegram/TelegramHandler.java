package ru.zgys.personalassistant.telegram;

import java.util.function.BiConsumer;

public record TelegramHandler(Route route, BiConsumer<Request, String> handle) {
    public record Route(Type type, String name) {}

    public enum Type { COMMAND, CALLBACK }

    public record Request(String ownerId, long updateId) {}
}
