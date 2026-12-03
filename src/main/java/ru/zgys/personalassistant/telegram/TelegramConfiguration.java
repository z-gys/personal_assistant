package ru.zgys.personalassistant.telegram;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
class TelegramConfiguration {
    @Bean
    LongSupplier telegramNanoTime() {
        return System::nanoTime;
    }

    @Bean(destroyMethod = "shutdownNow")
    ExecutorService telegramOperationWorkers() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("telegram-operation-", 0).factory());
    }

    @Bean(destroyMethod = "shutdownNow")
    ScheduledThreadPoolExecutor telegramOperationTimers() {
        ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("telegram-operation-timer").factory());
        timers.setRemoveOnCancelPolicy(true);
        return timers;
    }

    @Bean
    TelegramOwner telegramOwner(
            @Value("${OWNER_ID:}") String ownerId,
            @Value("${TELEGRAM_USER_ID:0}") long userId,
            @Value("${TELEGRAM_CHAT_ID:0}") long chatId) {
        return new TelegramOwner(ownerId.strip(), userId, chatId);
    }

    @Bean
    RestClient telegramRestClient(ConfigurableEnvironment environment) {
        Object value = environment.getSystemEnvironment().get("TELEGRAM_BOT_TOKEN");
        if (!(value instanceof String token) || !token.matches("[0-9]+:[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException(
                    "Задайте TELEGRAM_BOT_TOKEN в окружении процесса.");
        }
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(40));
        return RestClient.builder()
                .baseUrl("https://api.telegram.org/bot" + token)
                .requestFactory(requestFactory)
                .build();
    }
}
