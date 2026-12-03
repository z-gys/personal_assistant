package ru.zgys.personalassistant.telegram;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class PingHandlers {
    @Bean
    TelegramHandler pingCommand(TelegramApi api) {
        return new TelegramHandler(new TelegramHandler.Route(TelegramHandler.Type.COMMAND, "ping"),
                (request, arguments) -> api.sendMessage("Бот на связи.",
                        List.of(List.of(new TelegramApi.InlineButton("Проверить кнопку", "ping")))));
    }

    @Bean
    TelegramHandler pingCallback(TelegramApi api) {
        return new TelegramHandler(new TelegramHandler.Route(TelegramHandler.Type.CALLBACK, "ping"),
                (request, argument) -> api.sendMessage("Кнопка работает."));
    }
}
