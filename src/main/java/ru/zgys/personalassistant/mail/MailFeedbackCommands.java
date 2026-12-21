package ru.zgys.personalassistant.mail;

import java.time.InstantSource;
import java.util.regex.Pattern;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ru.zgys.personalassistant.telegram.TelegramApi;
import ru.zgys.personalassistant.telegram.TelegramHandler;

@Configuration(proxyBeanMethods = false)
class MailFeedbackCommands {
    private static final Pattern SINGLE_ARGUMENT = Pattern.compile("\\s*(\\S+)\\s*",
            Pattern.UNICODE_CHARACTER_CLASS);

    @Bean
    TelegramHandler mailMissedHandler(MailFeedback feedback, TelegramApi api, InstantSource clock) {
        return new TelegramHandler(new TelegramHandler.Route(TelegramHandler.Type.COMMAND, "mail_missed"),
                (request, argument) -> {
                    var link = SINGLE_ARGUMENT.matcher(argument);
                    boolean accepted = link.matches() && feedback.markMissed(
                            request.ownerId(), request.updateId(), link.group(1), clock.instant());
                    api.sendMessage(accepted ? "Отметил письмо как пропущенное важное."
                            : "Пришлите ссылку на письмо из рабочей Яндекс Почты.");
                });
    }

    @Bean
    TelegramHandler mailUnimportantHandler(MailFeedback feedback, TelegramApi api, InstantSource clock) {
        return new TelegramHandler(new TelegramHandler.Route(TelegramHandler.Type.COMMAND, "mail_unimportant"),
                (request, argument) -> {
                    var id = SINGLE_ARGUMENT.matcher(argument);
                    if (!id.matches()) {
                        api.sendMessage("Укажите один ID письма из брифа. Например, /mail_unimportant m-42");
                        return;
                    }
                    boolean accepted = feedback.markUnimportant(
                            request.ownerId(), request.updateId(), id.group(1), clock.instant());
                    api.sendMessage(accepted ? "Отметил письмо как ошибочно включённое в бриф."
                            : "Не нашёл письмо с таким ID. Скопируйте ID из брифа.");
                });
    }
}
