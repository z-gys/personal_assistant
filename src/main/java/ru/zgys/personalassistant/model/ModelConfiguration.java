package ru.zgys.personalassistant.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
class ModelConfiguration {
    @Bean
    LanguageModel languageModel(ConfigurableEnvironment environment, ObjectMapper mapper) {
        return new LanguageModel(modelApi(environment, this::restClient), mapper);
    }

    Optional<OpenAiApi> modelApi(ConfigurableEnvironment environment, Supplier<RestClient.Builder> restClient) {
        Map<String, Object> variables = environment.getSystemEnvironment();
        Object url = variables.get("LLAMA_BASE_URL");
        Object key = variables.get("LLAMA_API_KEY");
        if (url == null && key == null) {
            return Optional.empty();
        }
        if (!(key instanceof String apiKey) || apiKey.isBlank()) {
            throw new IllegalArgumentException("Задайте LLAMA_API_KEY в окружении процесса.");
        }
        String baseUrl = httpsBaseUrl(url);
        return Optional.of(OpenAiApi.builder()
                .baseUrl(baseUrl)
                .completionsPath("/chat/completions")
                .apiKey(apiKey)
                .restClientBuilder(restClient.get())
                .responseErrorHandler(new DefaultResponseErrorHandler())
                .build());
    }

    private RestClient.Builder restClient() {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(120));
        return RestClient.builder().requestFactory(requestFactory);
    }

    private String httpsBaseUrl(Object value) {
        String error = "Задайте LLAMA_BASE_URL с HTTPS-адресом API в окружении процесса.";
        if (!(value instanceof String url)) {
            throw new IllegalArgumentException(error);
        }
        URI uri;
        try {
            uri = URI.create(url.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(error);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(error);
        }
        return uri.toString().replaceFirst("/+$", "");
    }
}
