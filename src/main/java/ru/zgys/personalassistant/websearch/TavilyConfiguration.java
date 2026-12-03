package ru.zgys.personalassistant.websearch;

import java.net.http.HttpClient;
import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
class TavilyConfiguration {
    @Bean
    RestClient tavilyRestClient() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(20));
        return RestClient.builder().baseUrl("https://api.tavily.com").requestFactory(factory).build();
    }

    @Bean
    TavilySearch tavilySearch(@Qualifier("tavilyRestClient") RestClient client, ObjectMapper mapper) {
        return new TavilySearch(client, mapper, System::nanoTime);
    }
}
