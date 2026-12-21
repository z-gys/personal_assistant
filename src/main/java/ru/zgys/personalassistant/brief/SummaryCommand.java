package ru.zgys.personalassistant.brief;

import java.time.InstantSource;
import java.util.regex.Pattern;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ru.zgys.personalassistant.telegram.TelegramApi;
import ru.zgys.personalassistant.telegram.TelegramHandler;

@Configuration(proxyBeanMethods = false)
class SummaryCommand {
    private static final Pattern ARGUMENT = Pattern.compile("\\S", Pattern.UNICODE_CHARACTER_CLASS);

    @Bean
    TelegramHandler summaryHandler(BriefDelivery delivery, TelegramApi api, InstantSource clock) {
        return new TelegramHandler(new TelegramHandler.Route(TelegramHandler.Type.COMMAND, "summary"),
                (request, argument) -> {
                    if (ARGUMENT.matcher(argument).find()) {
                        api.sendMessage("Отправьте /summary без аргументов.");
                        return;
                    }
                    delivery.manual(BriefRequest.manual(request.ownerId(), clock.instant()));
                });
    }
}
