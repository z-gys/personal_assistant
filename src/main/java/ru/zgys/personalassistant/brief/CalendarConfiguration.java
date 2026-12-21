package ru.zgys.personalassistant.brief;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "CALDAV_URL")
class CalendarConfiguration {
    @Bean
    RestClient calDavRestClient() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(25));
        return RestClient.builder().requestFactory(factory).build();
    }

    @Bean
    CalDavCalendar calDavCalendar(ConfigurableEnvironment environment,
            @Qualifier("calDavRestClient") RestClient client) {
        URI url = collectionUrl(environment.getProperty("CALDAV_URL", ""));
        var variables = environment.getSystemEnvironment();
        if (!(variables.get("CALDAV_LOGIN") instanceof String login) || login.isBlank() || login.contains(":")
                || !(variables.get("CALDAV_APP_PASSWORD") instanceof String password) || password.isBlank()) {
            throw new IllegalArgumentException("Задайте CALDAV_LOGIN и CALDAV_APP_PASSWORD в окружении процесса.");
        }
        return new CalDavCalendar(client, url, login.strip(), password);
    }

    private static URI collectionUrl(String configured) {
        String error = "Задайте CALDAV_URL со ссылкой HTTPS из настроек Календаря на вкладке «Экспорт».";
        URI url;
        try {
            url = URI.create(configured.strip());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(error);
        }
        if (!"https".equalsIgnoreCase(url.getScheme()) || !"caldav.yandex.ru".equalsIgnoreCase(url.getHost())
                || url.getRawUserInfo() != null || url.getRawQuery() != null || url.getRawFragment() != null
                || !url.getPath().startsWith("/calendars/")
                || url.getPort() != -1 && url.getPort() != 443 && url.getPort() != 8443) {
            throw new IllegalArgumentException(error);
        }
        return url;
    }
}
