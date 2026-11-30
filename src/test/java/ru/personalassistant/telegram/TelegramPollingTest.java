package ru.personalassistant.telegram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "OWNER_ID=workspace-owner", "TELEGRAM_USER_ID=5000000001", "TELEGRAM_CHAT_ID=5000000002"
})
@DirtiesContext
class TelegramPollingTest {
    private static final long USER_ID = 5_000_000_001L;
    private static final long CHAT_ID = 5_000_000_002L;
    private static final String TOKEN = "123456:synthetic";
    private static final String INITIAL_POLL = """
            {"timeout":30,"allowed_updates":["message","callback_query"]}
            """;
    private static final ConcurrentLinkedQueue<Invocation> INVOCATIONS = new ConcurrentLinkedQueue<>();
    private static MockRestServiceServer server;

    @TestBean(enforceOverride = true)
    RestClient telegramRestClient;

    static RestClient telegramRestClient() {
        StandardEnvironment environment = new StandardEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return Map.of("TELEGRAM_BOT_TOKEN", TOKEN);
            }
        };
        RestClient.Builder builder = new TelegramConfiguration().telegramRestClient(environment).mutate();
        server = MockRestServiceServer.bindTo(builder).build();

        expect("getMe", "{}", "{\"username\":\"assistant_test_bot\"}");
        expect("getUpdates", INITIAL_POLL, "[" + String.join(",",
                message(10, USER_ID, CHAT_ID, "private", "/ping"),
                message(11, USER_ID + 1, CHAT_ID, "private", "/ping"),
                message(12, USER_ID, CHAT_ID + 1, "private", "/ping"),
                message(13, USER_ID, CHAT_ID, "group", "/ping"),
                message(14, USER_ID, CHAT_ID, "private", "/ping@other_bot"),
                message(15, USER_ID, CHAT_ID, "private", " /ping"),
                message(16, USER_ID, CHAT_ID, "private", "/ping-other"),
                message(17, USER_ID, CHAT_ID, "private",
                        "/probe@Assistant_Test_Bot  Сохранить\\nдве строки  "),
                callback(18, USER_ID, CHAT_ID, "private", "ping"),
                callback(19, USER_ID + 1, CHAT_ID, "private", "ping"),
                callback(20, USER_ID, CHAT_ID + 1, "private", "ping"),
                callback(21, USER_ID, CHAT_ID, "supergroup", "ping"),
                """
                {"update_id":22,"callback_query":{"id":"inline","from":{"id":5000000001},
                  "inline_message_id":"some-inline-message","data":"ping"}}
                """,
                callback(23, USER_ID, CHAT_ID, "private", "probe:item-42"),
                callback(24, USER_ID, CHAT_ID, "private", "unknown")) + "]");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Бот на связи.","reply_markup":{
                  "inline_keyboard":[[{"text":"Проверить кнопку","callback_data":"ping"}]]}}
                """, "{\"message_id\":1}");
        expect("answerCallbackQuery", "{\"callback_query_id\":\"callback-18\"}", "true");
        expect("sendMessage", "{\"chat_id\":5000000002,\"text\":\"Кнопка работает.\"}", "{\"message_id\":2}");
        expect("answerCallbackQuery", "{\"callback_query_id\":\"callback-23\"}", "true");
        expect("answerCallbackQuery", """
                {"callback_query_id":"callback-24","text":"Это действие больше недоступно."}
                """, "true");
        expect("getUpdates", """
                {"timeout":30,"allowed_updates":["message","callback_query"],"offset":25}
                """, "[]");
        server.expect(requestTo(endpoint("getUpdates")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json(INITIAL_POLL, JsonCompareMode.STRICT))
                .andRespond(request -> {
                    try {
                        new CountDownLatch(1).await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return withSuccess("{\"ok\":true,\"result\":[]}", MediaType.APPLICATION_JSON)
                            .createResponse(request);
                });
        return builder.build();
    }

    @Test
    void pollsAndDispatchesOnlyUpdatesFromTheConfiguredPrivateChat() {
        server.verify(Duration.ofSeconds(5));
        assertThat(INVOCATIONS).containsExactly(
                new Invocation(TelegramHandler.Type.COMMAND,
                        new TelegramHandler.Request("workspace-owner", 17), "Сохранить\nдве строки"),
                new Invocation(TelegramHandler.Type.CALLBACK,
                        new TelegramHandler.Request("workspace-owner", 23), "item-42"));
    }

    private static void expect(String method, String request, String result) {
        server.expect(requestTo(endpoint(method)))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json(request, JsonCompareMode.STRICT))
                .andRespond(withSuccess("{\"ok\":true,\"result\":" + result + "}", MediaType.APPLICATION_JSON));
    }

    private static String endpoint(String method) {
        return "https://api.telegram.org/bot" + TOKEN + "/" + method;
    }

    private static String message(int updateId, long userId, long chatId, String chatType, String text) {
        return """
                {"update_id":%d,"message":{"from":{"id":%d},"chat":{"id":%d,"type":"%s"},"text":"%s"}}
                """.formatted(updateId, userId, chatId, chatType, text);
    }

    private static String callback(int updateId, long userId, long chatId, String chatType, String data) {
        return """
                {"update_id":%d,"callback_query":{"id":"callback-%d","from":{"id":%d},"data":"%s",
                  "message":{"from":{"id":42},"chat":{"id":%d,"type":"%s"}}}}
                """.formatted(updateId, updateId, userId, data, chatId, chatType);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeHandlers {
        @Bean
        TelegramHandler probeCommand() {
            return probe(TelegramHandler.Type.COMMAND);
        }

        @Bean
        TelegramHandler probeCallback() {
            return probe(TelegramHandler.Type.CALLBACK);
        }

        private TelegramHandler probe(TelegramHandler.Type type) {
            return new TelegramHandler(new TelegramHandler.Route(type, "probe"),
                    (request, argument) -> INVOCATIONS.add(new Invocation(type, request, argument)));
        }
    }

    private record Invocation(TelegramHandler.Type type, TelegramHandler.Request request, String argument) {}
}
