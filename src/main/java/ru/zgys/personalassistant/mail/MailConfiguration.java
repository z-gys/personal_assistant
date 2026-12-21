package ru.zgys.personalassistant.mail;

import java.util.Properties;

import jakarta.mail.Session;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "IMAP_LOGIN")
class MailConfiguration {
    @Bean
    Inbox inbox(ConfigurableEnvironment environment) {
        var variables = environment.getSystemEnvironment();
        if (!(variables.get("IMAP_LOGIN") instanceof String login) || login.isBlank() || !login.contains("@")
                || !(variables.get("IMAP_APP_PASSWORD") instanceof String password) || password.isBlank()) {
            throw new IllegalArgumentException("Задайте IMAP_LOGIN и IMAP_APP_PASSWORD в окружении процесса.");
        }
        return new ImapInbox(Session.getInstance(imapProperties()), "imap.yandex.ru", 993, login.strip(), password);
    }

    static Properties imapProperties() {
        var properties = new Properties();
        properties.setProperty("mail.imap.ssl.enable", "true");
        properties.setProperty("mail.imap.ssl.checkserveridentity", "true");
        properties.setProperty("mail.imap.auth.mechanisms", "PLAIN");
        properties.setProperty("mail.imap.auth.login.disable", "true");
        properties.setProperty("mail.imap.connectiontimeout", "5000");
        properties.setProperty("mail.imap.timeout", "20000");
        properties.setProperty("mail.imap.writetimeout", "20000");
        properties.setProperty("mail.imap.peek", "true");
        return properties;
    }
}
