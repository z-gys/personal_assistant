package ru.zgys.personalassistant.model;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServiceUnavailable;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.obsidian.MarkdownIndex;
import ru.zgys.personalassistant.telegram.TelegramApi;
import ru.zgys.personalassistant.telegram.TelegramHandler;
import ru.zgys.personalassistant.telegram.TelegramOperation;
import ru.zgys.personalassistant.websearch.TavilySearch;

class AskOperationTest {
    private static final String MODEL_URL = "https://model.example.test/v1";
    private static final String WEB_URL = "https://api.tavily.com";
    private static final String INSUFFICIENT = "В Obsidian и веб-поиске недостаточно сведений для ответа.";
    private static final String RATE_LIMIT = "Лимит бесплатного веб-поиска исчерпан. Попробуйте позже.";
    private static final String WEB_UNAVAILABLE = "Веб-поиск сейчас недоступен. Попробуйте позже.";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path vault;

    @Test
    void answersFromARealIndexedFragmentAndAddsItsObsidianLink() throws IOException {
        Files.writeString(vault.resolve("Guide.md"), "Снимок восстановите в отдельный каталог и проверьте inventory.json.");
        String question = "Куда восстановить снимок?";

        try (var fixture = new Fixture(vault)) {
            fixture.expectCompletion().andExpect(request -> {
                assertThat(modelInput(request)).isEqualTo(MAPPER.readTree("""
                        {"question":"Куда восстановить снимок?","sources":[
                          {"id":"s1","text":"Снимок восстановите в отдельный каталог и проверьте inventory.json."}
                        ]}
                        """));
            }).andRespond(completion("""
                    {"status":"sufficient","answer":"📁 Восстановите его в отдельный каталог и проверьте inventory.json.",
                     "source_ids":["s1"]}
                    """));

            var reply = fixture.ask(question);
            assertThat(reply.disableLinkPreview()).isTrue();
            assertThat(reply.additionalMessages()).isEmpty();
            assertThat(reply.text()).isEqualTo("""
                    📁 Восстановите его в отдельный каталог и проверьте inventory.json.

                    Источники
                    1. obsidian://open?vault=Test%20Vault&file=Guide.md
                    """.stripTrailing());
            assertThat(reply.entities()).containsExactly(new TelegramApi.MessageEntity("code",
                    reply.text().indexOf("inventory.json"), "inventory.json".length()));
        }
    }

    @Test
    void answersAnInflectedQuestionLocallyAndRetriesAnEnglishAnswerInRussian() throws IOException {
        Files.writeString(vault.resolve("План.md"), "Выпуск состоится 3 декабря.");
        try (var fixture = new Fixture(vault)) {
            fixture.expectCompletion().andRespond(completion("""
                    {"status":"sufficient","answer":"Выпуск is ready to ship and will arrive tomorrow.","source_ids":["s1"]}
                    """));
            fixture.expectCompletion().andRespond(completion("""
                    {"status":"sufficient","answer":"Выпуск состоится 3 декабря.","source_ids":["s1"]}
                    """));
            assertThat(fixture.ask("Каков срок выпуска?").text()).startsWith("Выпуск состоится 3 декабря.");
        }
    }

    @Test
    void explainsTheConflictAndLinksTheNoteAndOriginalWikiPage() throws IOException {
        Files.writeString(vault.resolve("Retention.md"), "Регламент хранит выгрузки 7 дней. ".repeat(600));
        wikiNote("Policy.md", "https://wiki.example.test/dqf/retention#duration", "Регламент хранит выгрузки 14 дней.");
        try (var fixture = new Fixture(vault)) {
            fixture.expectCompletion().andRespond(request -> {
                JsonNode input = modelInput(request);
                return completion("""
                        {"status":"conflict","answer":"Заметка указывает 7 дней, а в Вики указано 14 дней.",
                         "source_ids":["%s","%s"]}
                        """.formatted(sourceId(input, "7 дней"), sourceId(input, "14 дней"))).createResponse(request);
            });

            var reply = fixture.ask("Какой регламент для выгрузок?");
            assertThat(reply.text()).isEqualTo("""
                    Заметка указывает 7 дней, а в Вики указано 14 дней.

                    Источники
                    1. obsidian://open?vault=Test%20Vault&file=Retention.md
                    2. https://wiki.example.test/dqf/retention#duration
                    """.stripTrailing());
        }
    }

    @Test
    void answersFromWebResultsWhenLocalEvidenceIsInsufficient() throws IOException {
        String question = "Как работает SQLite WAL?\nКратко, пожалуйста!";
        Files.writeString(vault.resolve("Private.md"), "SQLite WAL упомянут в локальной заметке без объяснения.");
        try (var fixture = new Fixture(vault)) {
            fixture.expectCompletion().andRespond(completion("""
                    {"status":"insufficient","answer":"Нужно объяснение.","source_ids":[]}
                    """));
            fixture.expectSearch(question).andRespond(webResults("""
                    {"title":"Другой материал","content":"SQLite поддерживает транзакции.",
                     "url":"https://unused.example.test/sqlite"},
                    {"title":"SQLite WAL","content":"В режиме WAL изменения записываются в журнал.",
                     "url":"https://sqlite.example.test/wal#overview"}
                    """));
            fixture.expectCompletion().andExpect(request -> {
                var input = modelInput(request);
                assertThat(input.get("question").asText()).isEqualTo(question);
                assertThat(input.get("sources").get(1)).isEqualTo(MAPPER.readTree("""
                        {"id":"s2","title":"SQLite WAL","text":"В режиме WAL изменения записываются в журнал."}
                        """));
                assertThat(input.toString()).doesNotContain("локальной заметке", "sqlite.example.test");
            }).andRespond(completion("""
                    {"status":"sufficient","answer":"В режиме WAL изменения записываются в журнал.",
                     "source_ids":["s2"]}
                    """));

            assertThat(fixture.ask(question).text()).isEqualTo("""
                    В режиме WAL изменения записываются в журнал.

                    Источники
                    1. https://sqlite.example.test/wal#overview
                    """.stripTrailing());
        }
    }

    @Test
    void reportsInsufficientEvidenceWithoutCallingTheModelForAnEmptySearch() {
        try (var fixture = new Fixture(vault)) {
            fixture.expectSearch("Кто подписывает выпуск?").andRespond(webResults(""));
            assertThat(fixture.ask("Кто подписывает выпуск?").text()).isEqualTo(INSUFFICIENT);
        }
    }

    @Test
    void reportsInsufficientEvidenceWhenTheModelFindsNoAnswerInTheFragments() throws IOException {
        Files.writeString(vault.resolve("Guide.md"), "Выпуск хранится в архиве.");
        try (var fixture = new Fixture(vault)) {
            fixture.expectCompletion().andRespond(completion("""
                    {"status":"insufficient","answer":"В источнике не указан подписант.","source_ids":[]}
                    """));
            fixture.expectSearch("Кто подписывает выпуск?").andRespond(webResults(""));
            assertThat(fixture.ask("Кто подписывает выпуск?").text()).isEqualTo(INSUFFICIENT);
        }
    }

    @Test
    void respectsTheRateLimitUntilItsBoundaryWhileLocalAnswersAndErrorsStillWork() throws IOException {
        String question = "Как работает SQLite WAL?";
        String localQuestion = "Где регламент?";
        try (var fixture = new Fixture(vault)) {
            fixture.expectSearch(question).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, "5"));
            fixture.expectSearch(question).andRespond(webResults(""));
            fixture.expectCompletion().andRespond(completion("""
                    {"status":"sufficient","answer":"Регламент указывает 7 дней.","source_ids":["s1"]}
                    """));
            fixture.expectCompletion().andRespond(completion("""
                    {"status":"conflict","answer":"Одна версия указывает 7 дней, другая 14 дней.","source_ids":["s1","s2"]}
                    """));

            assertThat(fixture.ask(question).text()).isEqualTo(RATE_LIMIT);
            fixture.nanoTime.set(SECONDS.toNanos(5) - 1);
            assertThat(fixture.ask(question).text()).isEqualTo(RATE_LIMIT);

            Files.writeString(vault.resolve("Guide.md"), "В регламент указан срок 7 дней.");
            assertThat(fixture.ask(localQuestion).text()).contains("7 дней", "file=Guide.md");
            wikiNote("Policy.md", "https://wiki.example.test/dqf/policy", "Регламент указывает срок 14 дней.");
            assertThat(fixture.ask(localQuestion).text()).contains("7 дней", "14 дней", "file=Guide.md",
                    "https://wiki.example.test/dqf/policy");
            Path invalid = Files.write(vault.resolve("Invalid.md"), new byte[] {(byte) 0xff});
            assertThatThrownBy(() -> fixture.ask(question)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Не удалось обновить индекс");
            Files.delete(invalid);

            fixture.nanoTime.set(SECONDS.toNanos(5));
            assertThat(fixture.ask(question).text()).isEqualTo(INSUFFICIENT);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"0", "-3", "Wed, 21 Oct 2015 07:28:00 GMT"})
    void aRateLimitWithoutPositiveSecondsAllowsTheNextCommand(String retryAfter) {
        String question = "Как работает SQLite WAL?";
        try (var fixture = new Fixture(vault)) {
            var limited = withStatus(HttpStatus.TOO_MANY_REQUESTS);
            if (retryAfter != null) {
                limited.header(HttpHeaders.RETRY_AFTER, retryAfter);
            }
            fixture.expectSearch(question).andRespond(limited);
            fixture.expectSearch(question).andRespond(webResults(""));

            assertThat(fixture.ask(question).text()).isEqualTo(RATE_LIMIT);
            assertThat(fixture.ask(question).text()).isEqualTo(INSUFFICIENT);
        }
    }

    @Test
    void reportsTransportHttpAndJsonFailuresWithoutAutomaticRetries() {
        String question = "Как работает SQLite WAL?";
        try (var fixture = new Fixture(vault)) {
            fixture.expectSearch(question).andRespond(withServiceUnavailable());
            fixture.expectSearch(question).andRespond(withException(new SocketTimeoutException("synthetic timeout")));
            fixture.expectSearch(question).andRespond(withSuccess("{broken", MediaType.APPLICATION_JSON));

            for (int attempt = 0; attempt < 3; attempt++) {
                assertThat(fixture.ask(question).text()).isEqualTo(WEB_UNAVAILABLE);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"status\":\"sufficient\",\"answer\":\"Ответ.\",\"source_ids\":[\"s1\",\"s99\"]}",
            "{\"status\":\"sufficient\",\"answer\":\"Ответ.\",\"source_ids\":[]}",
            "{\"status\":\"conflict\",\"answer\":\"Ответ.\",\"source_ids\":[\"s1\",\"s1\"]}",
            "{\"status\":\"insufficient\",\"answer\":\"Ответ.\",\"source_ids\":[\"s1\"]}",
            "{\"status\":\"sufficient\",\"answer\":\"   \",\"source_ids\":[\"s1\"]}",
            "{\"status\":\"sufficient\",\"answer\":\"Смотри https://invented.example.test.\",\"source_ids\":[\"s1\"]}",
            "{\"status\":\"sufficient\",\"answer\":\"Смотри invented.example.org.\",\"source_ids\":[\"s1\"]}",
            "{\"status\":\"sufficient\",\"answer\":\"Открой 192.0.2.10.\",\"source_ids\":[\"s1\"]}"
    })
    void rejectsAnAnswerWithInvalidSourceReferencesOrAnUnsupportedModelLink(String result) throws IOException {
        Files.writeString(vault.resolve("Guide.md"), "Вот регламент для выкладки.");
        try (var fixture = new Fixture(vault)) {
            fixture.expectCompletion().andRespond(completion(result));
            assertThatThrownBy(() -> fixture.ask("Где регламент?")).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("некорректным текстом или идентификаторами");
        }
    }

    @Test
    void reportsIndexFailureWithoutCallingTheModel() {
        try (var fixture = new Fixture(vault.resolve("missing"))) {
            assertThatThrownBy(() -> fixture.ask("Где регламент?")).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Не удалось построить индекс Obsidian");
        }
    }

    @Test
    void preservesModelUnavailabilityAsAnOperationFailure() throws IOException {
        Files.writeString(vault.resolve("Guide.md"), "Вот регламент для выкладки.");
        try (var fixture = new Fixture(vault)) {
            fixture.expectCompletion().andRespond(withServiceUnavailable());
            assertThatThrownBy(() -> fixture.ask("Где регламент?")).isInstanceOfSatisfying(ModelException.class,
                    error -> assertThat(error.reason()).isEqualTo(ModelException.Reason.UNAVAILABLE));
        }
    }

    @Test
    void keepsBothLongSourceLinksIntactAcrossTelegramMessages() throws IOException {
        String first = "https://wiki.example.test/" + "a".repeat(2100);
        String second = "https://wiki.example.test/" + "b".repeat(2100);
        wikiNote("One.md", first, "Регламент устанавливает срок 7 дней.");
        wikiNote("Two.md", second, "Регламент устанавливает срок 14 дней.");
        try (var fixture = new Fixture(vault)) {
            fixture.expectCompletion().andRespond(completion("""
                    {"status":"conflict","answer":"Одна версия указывает 7 дней, другая 14 дней.",
                     "source_ids":["s1","s2"]}
                    """));

            var reply = fixture.ask("Какой регламент?");
            assertThat(reply.text()).endsWith(first).hasSizeLessThanOrEqualTo(TelegramApi.MAX_MESSAGE_LENGTH);
            assertThat(reply.additionalMessages()).containsExactly("2. " + second);
        }
    }

    private void wikiNote(String filename, String url, String text) throws IOException {
        Path wiki = Files.createDirectories(vault.resolve("Работа/DQF/Яндекс Вики"));
        Files.writeString(wiki.resolve(filename), "---\nsource_url: '" + url + "'\n---\n" + text);
    }

    private static JsonNode modelInput(ClientHttpRequest request) throws IOException {
        var body = MAPPER.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
        return MAPPER.readTree(body.path("messages").get(1).path("content").asText());
    }

    private static String sourceId(JsonNode input, String matchingText) {
        return input.get("sources").valueStream().filter(source -> source.get("text").asText().contains(matchingText))
                .findFirst().orElseThrow().get("id").asText();
    }

    private static ResponseCreator completion(String answer) {
        var body = MAPPER.createObjectNode();
        body.putArray("choices").addObject().put("finish_reason", "stop")
                .putObject("message").put("role", "assistant").put("content", answer);
        return withSuccess(body.toString(), MediaType.APPLICATION_JSON);
    }

    private static ResponseCreator webResults(String entries) {
        return withSuccess("{\"results\":[" + entries + "]}", MediaType.APPLICATION_JSON);
    }

    private static class Fixture implements AutoCloseable {
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final MockRestServiceServer server;
        private final MockRestServiceServer webServer;
        private final AtomicLong nanoTime = new AtomicLong();

        Fixture(Path vault) {
            RestClient.Builder builder = RestClient.builder();
            server = MockRestServiceServer.bindTo(builder).build();
            RestClient.Builder webClient = RestClient.builder().baseUrl(WEB_URL);
            webServer = MockRestServiceServer.bindTo(webClient).build();
            var webSearch = new TavilySearch(webClient.build(), MAPPER, nanoTime::get);
            var environment = new StandardEnvironment() {
                @Override
                public Map<String, Object> getSystemEnvironment() {
                    return Map.of("LLAMA_BASE_URL", MODEL_URL, "LLAMA_API_KEY", "synthetic-key");
                }
            };
            var api = new ModelConfiguration().modelApi(environment, () -> builder);
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("testVault", Map.of(
                    "assistant.obsidian.path", vault.toString(), "assistant.obsidian.vault-name", "Test Vault")));
            context.registerBean(ObjectMapper.class, () -> MAPPER);
            context.registerBean(LanguageModel.class, () -> new LanguageModel(api, MAPPER));
            context.registerBean(TavilySearch.class, () -> webSearch);
            context.register(MarkdownIndex.class);
            context.scan("ru.zgys.personalassistant.ask");
            context.refresh();
        }

        ResponseActions expectCompletion() {
            return server.expect(requestTo(MODEL_URL + "/chat/completions"))
                    .andExpect(jsonPath("$.response_format.type").value("json_object"));
        }

        ResponseActions expectSearch(String question) {
            var body = MAPPER.createObjectNode().put("query", question).put("search_depth", "basic")
                    .put("auto_parameters", false).put("max_results", 3).put("include_answer", false);
            return webServer.expect(requestTo(WEB_URL + "/search"))
                    .andExpect(header("X-Tavily-Access-Mode", "keyless"))
                    .andExpect(content().json(body.toString(), JsonCompareMode.STRICT));
        }

        TelegramOperation.Reply ask(String question) {
            var operation = context.getBean("askOperation", TelegramOperation.class);
            assertThat(operation.command()).isEqualTo(TelegramOperation.Command.ASK);
            return operation.prepare().apply(new TelegramHandler.Request("workspace-owner", 41), question).publish();
        }

        @Override
        public void close() {
            try (context) {
                server.verify();
                webServer.verify();
            }
        }
    }
}
