package ru.zgys.personalassistant.model;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.test.web.client.match.MockRestRequestMatchers;
import org.springframework.test.web.client.response.MockRestResponseCreators;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.obsidian.ToolLinks;
import ru.zgys.personalassistant.telegram.TelegramOperation;

public final class LinkOperationFixture implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MODEL = "https://model.example.test/v1";

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final MockRestServiceServer source;
    private final MockRestServiceServer model;
    private final Path temporaryDatabase;

    public LinkOperationFixture(Path vault) throws IOException {
        this(vault, Files.createTempFile("link-operation-", ".sqlite3"), true);
    }

    public LinkOperationFixture(Path vault, Path database) {
        this(vault, database, false);
    }

    private LinkOperationFixture(Path vault, Path database, boolean temporary) {
        temporaryDatabase = temporary ? database : null;
        RestClient.Builder sourceClient = RestClient.builder();
        source = MockRestServiceServer.bindTo(sourceClient).build();
        RestClient.Builder modelClient = RestClient.builder();
        model = MockRestServiceServer.bindTo(modelClient).build();
        var api = OpenAiApi.builder().baseUrl(MODEL).apiKey("synthetic-key").completionsPath("/chat/completions")
                .restClientBuilder(modelClient).responseErrorHandler(new DefaultResponseErrorHandler()).build();

        context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("vault", Map.of("assistant.obsidian.path", vault.toString(),
                        "assistant.sqlite.path", database.toString())));
        context.scan("ru.zgys.personalassistant.links", "ru.zgys.personalassistant.obsidian");
        context.registerBean("linkRestClient", RestClient.class, sourceClient::build,
                definition -> definition.setPrimary(true));
        context.registerBean(ObjectMapper.class, () -> JSON);
        context.registerBean(LanguageModel.class, () -> new LanguageModel(Optional.of(api), JSON));
        context.refresh();
    }

    public List<TelegramOperation.Callback> callbacks() {
        return List.copyOf(context.getBeansOfType(TelegramOperation.Callback.class).values());
    }

    public ToolLinks toolLinks() {
        return context.getBean(ToolLinks.class);
    }

    public TelegramOperation operation(TelegramOperation.Command command) {
        return context.getBeansOfType(TelegramOperation.class).values().stream()
                .filter(operation -> operation.command() == command).findFirst().orElseThrow();
    }

    public ResponseActions expectSource(String url) {
        return source.expect(MockRestRequestMatchers.requestTo(url));
    }

    public ResponseActions expectCompletion() {
        return model.expect(MockRestRequestMatchers.requestTo(MODEL + "/chat/completions"));
    }

    public static ResponseCreator description(String value) {
        return completion(JSON.createObjectNode().put("description", value).toString());
    }

    public static ResponseCreator completion(String value) {
        var completion = JSON.createObjectNode();
        completion.putArray("choices").addObject().put("finish_reason", "stop")
                .putObject("message").put("role", "assistant").put("content", value);
        return MockRestResponseCreators.withSuccess(completion.toString(), MediaType.APPLICATION_JSON);
    }

    @Override
    public void close() throws IOException {
        try {
            context.close();
            source.verify();
            model.verify();
        } finally {
            if (temporaryDatabase != null) {
                Files.deleteIfExists(temporaryDatabase);
            }
        }
    }
}
