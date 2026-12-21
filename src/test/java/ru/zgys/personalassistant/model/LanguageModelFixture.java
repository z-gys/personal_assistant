package ru.zgys.personalassistant.model;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestClient;

public final class LanguageModelFixture {
    private static final String BASE_URL = "https://model.example.test/v1";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final MockRestServiceServer server;
    private final LanguageModel model;

    public LanguageModelFixture() {
        var client = RestClient.builder();
        server = MockRestServiceServer.bindTo(client).build();
        var api = OpenAiApi.builder().baseUrl(BASE_URL).apiKey("synthetic-key").completionsPath("/chat/completions")
                .restClientBuilder(client).responseErrorHandler(new DefaultResponseErrorHandler()).build();
        model = new LanguageModel(Optional.of(api), JSON);
    }

    public LanguageModel model() {
        return model;
    }

    public ResponseActions expectCompletion() {
        return server.expect(requestTo(BASE_URL + "/chat/completions"));
    }

    public static ResponseCreator completion(String value) {
        var response = JSON.createObjectNode();
        response.putArray("choices").addObject().put("finish_reason", "stop")
                .putObject("message").put("role", "assistant").put("content", value);
        return withSuccess(response.toString(), MediaType.APPLICATION_JSON);
    }

    public void verify() {
        server.verify();
    }
}
