package ru.zgys.personalassistant.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.SocketTimeoutException;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.web.client.RestClient;

class LanguageModelTest {
    private static final String BASE_URL = "https://model.example.test/llama/v1";
    private static final String SCHEMA = """
            {"type":"object","required":["ids"],"additionalProperties":false,
             "properties":{"ids":{"type":"array","items":{"type":"string"}}}}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private MockRestServiceServer server;
    private LanguageModel model;
    private ObjectNode schema;

    @BeforeEach
    void configureAdapter() throws JsonProcessingException {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        var api = new ModelConfiguration().modelApi(environment(Map.of(
                "LLAMA_BASE_URL", BASE_URL + "/", "LLAMA_API_KEY", "synthetic-key")), () -> builder);
        model = new LanguageModel(api, mapper);
        schema = mapper.readValue(SCHEMA, ObjectNode.class);
    }

    @Test
    void returnsTextFromTheSelectedModel() {
        expectCompletion().andExpect(content().json("""
                {"model":"gemma-4-12b-it-Q6_K","temperature":0.0,"stream":false,
                 "messages":[{"role":"system","content":"Ответь по-русски."},
                             {"role":"user","content":"Как дела?"}]}
                """, JsonCompareMode.STRICT))
                .andRespond(withSuccess(completion("Хорошо.", "stop"), MediaType.APPLICATION_JSON));

        assertThat(model.text("Ответь по-русски.", "Как дела?")).isEqualTo("Хорошо.");
        server.verify();
    }

    @Test
    void requestsTheScenarioSchemaAndReturnsValidatedData() throws JsonProcessingException {
        expectCompletion().andExpect(content().json("""
                {"model":"gemma-4-12b-it-Q6_K","temperature":0.0,"stream":false,
                 "messages":[{"role":"system","content":"Выбери ID."},
                             {"role":"user","content":"Письмо m1"}],
                 "response_format":{"type":"json_object","schema":%s}}
                """.formatted(SCHEMA), JsonCompareMode.STRICT))
                .andRespond(withSuccess(completion("{\"ids\":[\"m1\"]}", "stop"), MediaType.APPLICATION_JSON));

        assertThat(model.structured("Выбери ID.", "Письмо m1", schema))
                .isEqualTo(mapper.readTree("{\"ids\":[\"m1\"]}"));
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{}", "null", "{\"ids\":[1]}", "{\"ids\":[],\"extra\":true}",
            "{\"ids\":[]} {}", "{\"ids\":[],\"ids\":[]}"})
    void rejectsMalformedJsonAndSchemaViolations(String result) {
        expectCompletion().andRespond(withSuccess(completion(result, "stop"), MediaType.APPLICATION_JSON));

        assertThatExceptionOfType(ModelException.class)
                .isThrownBy(() -> model.structured("Выбери ID.", "Письмо m1", schema))
                .withNoCause()
                .satisfies(error -> assertThat(error.reason()).isEqualTo(ModelException.Reason.INVALID_RESPONSE));
        server.verify();
    }

    @Test
    void rejectsTruncatedGenerationEvenIfItsContentMatchesTheSchema() {
        expectCompletion().andRespond(withSuccess(completion("{\"ids\":[]}", "length"), MediaType.APPLICATION_JSON));

        assertThatExceptionOfType(ModelException.class)
                .isThrownBy(() -> model.structured("Выбери ID.", "Письмо m1", schema))
                .satisfies(error -> assertThat(error.reason()).isEqualTo(ModelException.Reason.INVALID_RESPONSE));
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"choices\":[]}", "ошибка вместо JSON"})
    void rejectsInvalidChatCompletion(String body) {
        expectCompletion().andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertThatExceptionOfType(ModelException.class)
                .isThrownBy(() -> model.text("Ответь.", "Вопрос"))
                .withNoCause()
                .satisfies(error -> assertThat(error.reason()).isEqualTo(ModelException.Reason.INVALID_RESPONSE));
        server.verify();
    }

    @Test
    void reportsNetworkFailureWithoutRetryingOrExposingTransportDetails() {
        expectCompletion().andRespond(withException(new SocketTimeoutException("internal transport details")));

        assertUnavailable(model);
        server.verify();
    }

    @Test
    void reportsHttpFailureWithoutExposingTheResponseBody() {
        expectCompletion().andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).body("internal provider error"));

        assertUnavailable(model);
        server.verify();
    }

    @Test
    void reportsModelUnavailableWithoutConfiguration() {
        assertUnavailable(new ModelConfiguration().languageModel(environment(Map.of()), mapper));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://model.example.test/v1", "https://user@model.example.test/v1",
            "https://model.example.test/v1?key=private", "https://model.example.test/v1#fragment", "https:relative"})
    void requiresAnHttpsBaseUrlWithNoEmbeddedCredentials(String baseUrl) {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> new ModelConfiguration().languageModel(environment(Map.of(
                        "LLAMA_BASE_URL", baseUrl, "LLAMA_API_KEY", "synthetic-key")), mapper))
                .withMessageContaining("LLAMA_BASE_URL")
                .withNoCause();
    }

    @Test
    void requiresTheKeyWhenTheUrlIsConfigured() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> new ModelConfiguration().languageModel(environment(Map.of("LLAMA_BASE_URL", BASE_URL)),
                        mapper))
                .withMessageContaining("LLAMA_API_KEY");
    }

    private ResponseActions expectCompletion() {
        return server.expect(requestTo(BASE_URL + "/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer synthetic-key"));
    }

    private String completion(String text, String finishReason) {
        ObjectNode completion = mapper.createObjectNode();
        ObjectNode choice = completion.putArray("choices").addObject();
        choice.put("finish_reason", finishReason)
                .putObject("message").put("role", "assistant").put("content", text);
        return completion.toString();
    }

    private void assertUnavailable(LanguageModel model) {
        assertThatExceptionOfType(ModelException.class)
                .isThrownBy(() -> model.text("Ответь.", "Вопрос"))
                .withMessage("Сервис модели недоступен.")
                .withNoCause()
                .satisfies(error -> assertThat(error.reason()).isEqualTo(ModelException.Reason.UNAVAILABLE));
    }

    private static StandardEnvironment environment(Map<String, Object> variables) {
        return new StandardEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return variables;
            }
        };
    }
}
