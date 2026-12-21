package ru.zgys.personalassistant.dqf;

import java.io.IOException;
import java.net.http.HttpClient;
import java.sql.SQLException;
import java.time.Duration;
import java.time.InstantSource;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.obsidian.DqfFiles;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "WIKI_ROOT_URL")
class DqfConfiguration {
    @Bean
    ThreadPoolTaskScheduler dqfScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("dqf-sync-");
        return scheduler;
    }

    @Bean
    DqfSync dqfSync(ConfigurableEnvironment environment, InstantSource clock, @Value("${OWNER_ID:}") String owner,
            @Value("${WIKI_SYNC_TIME:03:00}") String syncTime,
            @Value("${assistant.sqlite.path:data/personal-assistant.sqlite3}") String database,
            @Value("${assistant.obsidian.path:}") String vault, @Value("${assistant.obsidian.vault-name:}") String name)
            throws IOException, SQLException {
        var variables = environment.getSystemEnvironment();
        if (!(variables.get("WIKI_ORG_ID") instanceof String organization) || organization.isBlank()
                || !(variables.get("WIKI_TOKEN") instanceof String token) || token.isBlank()) {
            throw new IllegalArgumentException("Задайте WIKI_ORG_ID и WIKI_TOKEN в окружении процесса.");
        }
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(25));
        var wiki = new WikiTree(RestClient.builder().requestFactory(factory),
                environment.getRequiredProperty("WIKI_ROOT_URL"), organization.strip(), token.strip());
        var time = LocalTime.parse(syncTime, DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT));
        return new DqfSync(owner.strip(), wiki, new DqfFiles(vault, name), new DqfStore(database), clock, time);
    }
}
