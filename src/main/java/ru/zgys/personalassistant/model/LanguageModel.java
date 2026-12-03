package ru.zgys.personalassistant.model;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialects;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletion;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletion.Choice;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionFinishReason;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.Role;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

public final class LanguageModel {
    private static final String MODEL_ID = "gemma-4-12b-it-Q6_K";
    private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDialect(Dialects.getDraft202012());

    private final Optional<OpenAiApi> api;
    private final ObjectReader jsonReader;

    LanguageModel(Optional<OpenAiApi> api, ObjectMapper mapper) {
        this.api = api;
        this.jsonReader = mapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    public String text(String instructions, String input) {
        return complete(request(instructions, input));
    }

    /** The schema is supplied by the calling scenario and must describe a JSON object. */
    public JsonNode structured(String instructions, String input, ObjectNode schema) {
        Schema validator = SCHEMAS.getSchema(schema);
        ChatCompletionRequest request = request(instructions, input);
        request.extraBody().put("response_format", Map.of("type", "json_object", "schema", schema));
        String text = complete(request);

        JsonNode value;
        try {
            value = jsonReader.readTree(text);
        } catch (JsonProcessingException e) {
            throw ModelException.invalidResponse();
        }
        if (!value.isObject() || !validator.validate(value).isEmpty()) {
            throw ModelException.invalidResponse();
        }
        return value;
    }

    private static ChatCompletionRequest request(String instructions, String input) {
        return new ChatCompletionRequest(List.of(
                new ChatCompletionMessage(instructions, Role.SYSTEM),
                new ChatCompletionMessage(input, Role.USER)), MODEL_ID, 0.0);
    }

    private String complete(ChatCompletionRequest request) {
        OpenAiApi client = api.orElseThrow(ModelException::unavailable);
        ResponseEntity<ChatCompletion> response;
        try {
            response = client.chatCompletionEntity(request);
        } catch (ResourceAccessException | RestClientResponseException e) {
            throw ModelException.unavailable();
        } catch (RestClientException e) {
            throw ModelException.invalidResponse();
        }

        if (!response.getStatusCode().is2xxSuccessful()) {
            throw ModelException.unavailable();
        }
        ChatCompletion completion = response.getBody();
        if (completion == null || completion.choices() == null || completion.choices().size() != 1) {
            throw ModelException.invalidResponse();
        }
        Choice choice = completion.choices().getFirst();
        if (choice == null || choice.finishReason() != ChatCompletionFinishReason.STOP) {
            throw ModelException.invalidResponse();
        }
        ChatCompletionMessage message = choice.message();
        if (message == null || message.role() != Role.ASSISTANT || StringUtils.hasText(message.refusal())
                || (message.toolCalls() != null && !message.toolCalls().isEmpty())
                || !(message.rawContent() instanceof String text) || text.isBlank()) {
            throw ModelException.invalidResponse();
        }
        return text;
    }
}
