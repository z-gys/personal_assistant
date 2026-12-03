package ru.zgys.personalassistant.telegram;

record TelegramOwner(String id, long userId, long chatId) {
    TelegramOwner {
        if (id.isBlank() || userId <= 0 || chatId <= 0) {
            throw new IllegalArgumentException(
                    "Задайте OWNER_ID и положительные TELEGRAM_USER_ID и TELEGRAM_CHAT_ID.");
        }
    }
}
