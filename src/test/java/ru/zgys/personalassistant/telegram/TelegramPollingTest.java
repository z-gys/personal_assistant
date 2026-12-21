package ru.zgys.personalassistant.telegram;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.mail.MailFeedback;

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
    private static final CountDownLatch OPERATION_STARTED = new CountDownLatch(1);
    private static final CountDownLatch RELEASE_OPERATION = new CountDownLatch(1);
    private static final CountDownLatch OFFSET_ADVANCED = new CountDownLatch(1);
    private static final Instant DEADLINE = Instant.parse("2026-12-01T15:00:00Z");
    private static final AtomicReference<Instant> NOW = new AtomicReference<>(DEADLINE.minusSeconds(60));
    private static MockRestServiceServer server;
    private static MockRestServiceServer tavilyServer;

    @TempDir
    static Path tempDirectory;

    @TestBean(enforceOverride = true)
    RestClient telegramRestClient;

    @TestBean(enforceOverride = true)
    RestClient tavilyRestClient;

    @TestBean(enforceOverride = true)
    InstantSource taskTime;

    @TestBean(enforceOverride = true)
    TelegramOperation saveArticleOperation;

    static InstantSource taskTime() {
        return NOW::get;
    }

    static RestClient tavilyRestClient() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.tavily.com");
        tavilyServer = MockRestServiceServer.bindTo(builder).build();
        tavilyServer.expect(requestTo("https://api.tavily.com/search"))
                .andExpect(method(HttpMethod.POST)).andExpect(content().json("""
                        {"query":"Где регламент?","search_depth":"basic","auto_parameters":false,
                         "max_results":3,"include_answer":false}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess("{\"results\":[]}", MediaType.APPLICATION_JSON));
        return builder.build();
    }

    @DynamicPropertySource
    static void databasePath(DynamicPropertyRegistry registry) {
        registry.add("assistant.sqlite.path", () -> tempDirectory.resolve("polling.sqlite3").toString());
        registry.add("assistant.obsidian.path", () -> tempDirectory.toString());
    }

    static RestClient telegramRestClient() {
        StandardEnvironment environment = new StandardEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return Map.of("TELEGRAM_BOT_TOKEN", TOKEN);
            }
        };
        RestClient.Builder builder = new TelegramConfiguration().telegramRestClient(environment).mutate();
        server = MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();

        String missedMail = message(41, USER_ID, CHAT_ID, "private",
                "/mail_missed@Assistant_Test_Bot \u00a0https://mail.360.yandex.ru/?uid=1001#/message/12345\u202f ");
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
                callback(24, USER_ID, CHAT_ID, "private", "unknown"),
                message(25, USER_ID + 1, CHAT_ID, "private", "/add_task Чужая задача"),
                message(26, USER_ID, CHAT_ID, "private", "/add_task Подготовить демо --due 2026-12-01"),
                message(27, USER_ID, CHAT_ID, "private", "/save_article https://example.test/probe"),
                callback(28, USER_ID + 1, CHAT_ID, "private", "complete_task:1"),
                callback(29, USER_ID, CHAT_ID + 1, "private", "complete_task:1"),
                callback(30, USER_ID, CHAT_ID, "supergroup", "complete_task:1"),
                callback(31, USER_ID, CHAT_ID, "private", "complete_task:1"),
                callback(31, USER_ID, CHAT_ID, "private", "complete_task:1"),
                callback(32, USER_ID, CHAT_ID, "private", "complete_task:1"),
                callback(33, USER_ID, CHAT_ID, "private", "complete_task:42"),
                callback(34, USER_ID, CHAT_ID, "private", "complete_task:9223372036854775808"),
                message(35, USER_ID, CHAT_ID, "private", "/add_task Сверить задачу --due 2026-12-01"),
                message(36, USER_ID, CHAT_ID, "private", "/ask Где регламент?"),
                message(37, USER_ID + 1, CHAT_ID, "private", "/summary"),
                message(38, USER_ID, CHAT_ID, "private", "/summary завтра"),
                message(39, USER_ID, CHAT_ID, "private", "/summary@Assistant_Test_Bot"),
                message(40, USER_ID + 1, CHAT_ID, "private",
                        "/mail_missed https://mail.360.yandex.ru/?uid=1001#/message/12345"),
                missedMail, missedMail,
                message(42, USER_ID, CHAT_ID, "private", "/mail_missed https://example.org/article"),
                message(43, USER_ID + 1, CHAT_ID, "private", "/mail_unimportant m-99"),
                message(44, USER_ID, CHAT_ID, "private", "/mail_unimportant"),
                message(45, USER_ID, CHAT_ID, "private", "/mail_unimportant m-42\u00a0m-43"),
                message(46, USER_ID, CHAT_ID, "private", "/mail_unimportant@Assistant_Test_Bot m-99")) + "]");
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
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Добавил задачу „Подготовить демо“. Дедлайн — 01.12.2026 в 18:00 МСК.",
                  "reply_markup":{"inline_keyboard":[[{"text":"Закрыть №1","callback_data":"complete_task:1"}]]}}
                """, "{\"message_id\":3}");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Сейчас прочитаю статью."}
                """, "{\"message_id\":4}");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Результат проверки.","link_preview_options":{"is_disabled":true},
                 "entities":[{"type":"code","offset":0,"length":9}]}
                """, "{\"message_id\":5}");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Продолжение результата.","link_preview_options":{"is_disabled":true}}
                """, "{\"message_id\":9}");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Сейчас поищу."}
                """, "{\"message_id\":10}");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"В Obsidian и веб-поиске недостаточно сведений для ответа."}
                """, "{\"message_id\":11}");
        expect("answerCallbackQuery", "{\"callback_query_id\":\"callback-31\"}", "true");
        server.expect(requestTo(endpoint("answerCallbackQuery")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"callback_query_id\":\"callback-31\"}", JsonCompareMode.STRICT))
                .andRespond(withBadRequest());
        expect("answerCallbackQuery", "{\"callback_query_id\":\"callback-32\"}", "true");
        expect("answerCallbackQuery", "{\"callback_query_id\":\"callback-33\"}", "true");
        expect("answerCallbackQuery", "{\"callback_query_id\":\"callback-34\"}", "true");
        expect("sendMessage", "{\"chat_id\":5000000002,\"text\":\"Задача выполнена.\"}", "{\"message_id\":6}");
        expectReplyTwice("Задача уже выполнена.");
        expectReplyTwice("Задача недоступна.");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Добавил задачу „Сверить задачу“. Дедлайн — 01.12.2026 в 18:00 МСК.",
                  "reply_markup":{"inline_keyboard":[[{"text":"Закрыть №2","callback_data":"complete_task:2"}]]}}
                """, "{\"message_id\":7}");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Наступил срок задачи №2.\\nСверить задачу",
                  "reply_markup":{"inline_keyboard":[[{"text":"Закрыть №2","callback_data":"complete_task:2"}]]}}
                """, "{\"message_id\":8}");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Отправьте /summary без аргументов."}
                """, "{\"message_id\":12}");
        expect("sendMessage", """
                {"chat_id":5000000002,
                 "text":"Бриф на 01.12.2026\\n\\nОткрытые задачи\\n\\n№2 Сверить задачу\\nДедлайн — 01.12.2026 в 18:00 МСК.",
                 "reply_markup":{"inline_keyboard":[[{"text":"Закрыть №2","callback_data":"complete_task:2"}]]}}
                """, "{\"message_id\":13}");
        expectReplyTwice("Отметил письмо как пропущенное важное.");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Пришлите ссылку на письмо из рабочей Яндекс Почты."}
                """, "{\"message_id\":14}");
        expectReplyTwice("Укажите один ID письма из брифа. Например, /mail_unimportant m-42");
        expect("sendMessage", """
                {"chat_id":5000000002,"text":"Не нашёл письмо с таким ID. Скопируйте ID из брифа."}
                """, "{\"message_id\":15}");
        server.expect(requestTo(endpoint("getUpdates")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"timeout":30,"allowed_updates":["message","callback_query"],"offset":47}
                        """, JsonCompareMode.STRICT))
                .andRespond(request -> {
                    OFFSET_ADVANCED.countDown();
                    return withSuccess("{\"ok\":true,\"result\":[]}", MediaType.APPLICATION_JSON)
                            .createResponse(request);
                });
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
    void pollsAndDispatchesOnlyUpdatesFromTheConfiguredPrivateChatAndRemindsAboutOpenTasks(
            @Autowired MailFeedback feedback) throws Exception {
        try {
            assertThat(OPERATION_STARTED.await(5, SECONDS)).isTrue();
            assertThat(OFFSET_ADVANCED.await(5, SECONDS)).isTrue();
            NOW.set(DEADLINE);
        } finally {
            RELEASE_OPERATION.countDown();
        }
        server.verify(Duration.ofSeconds(5));
        tavilyServer.verify();
        assertThat(feedback.missedCount("workspace-owner", DEADLINE)).isOne();
        assertThat(feedback.unimportantCount("workspace-owner", DEADLINE)).isZero();
        assertThat(INVOCATIONS).containsExactly(
                new Invocation(TelegramHandler.Type.COMMAND,
                        new TelegramHandler.Request("workspace-owner", 17), "Сохранить\nдве строки"),
                new Invocation(TelegramHandler.Type.CALLBACK,
                        new TelegramHandler.Request("workspace-owner", 23), "item-42"),
                new Invocation(TelegramHandler.Type.COMMAND,
                        new TelegramHandler.Request("workspace-owner", 27), "https://example.test/probe"));
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + tempDirectory.resolve("polling.sqlite3"));
                var statement = connection.createStatement();
                var tasks = statement.executeQuery("""
                        SELECT owner_id, telegram_update_id, created_at_ms, completed_at_ms,
                               completed_telegram_update_id FROM tasks ORDER BY id
                        """)) {
            assertThat(tasks.next()).isTrue();
            assertThat(tasks.getString("owner_id")).isEqualTo("workspace-owner");
            assertThat(tasks.getLong("telegram_update_id")).isEqualTo(26);
            assertThat(tasks.getLong("completed_at_ms")).isGreaterThanOrEqualTo(tasks.getLong("created_at_ms"));
            assertThat(tasks.getLong("completed_telegram_update_id")).isEqualTo(31);
            assertThat(tasks.next()).isTrue();
            assertThat(tasks.getString("owner_id")).isEqualTo("workspace-owner");
            assertThat(tasks.getLong("telegram_update_id")).isEqualTo(35);
            assertThat(tasks.getObject("completed_at_ms")).isNull();
            assertThat(tasks.next()).isFalse();
        }
    }

    private static void expectReplyTwice(String text) {
        server.expect(times(2), requestTo(endpoint("sendMessage")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"chat_id":5000000002,"text":"%s"}
                        """.formatted(text), JsonCompareMode.STRICT))
                .andRespond(withSuccess("{\"ok\":true,\"result\":{}}", MediaType.APPLICATION_JSON));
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

    static TelegramOperation saveArticleOperation() {
        return new TelegramOperation(TelegramOperation.Command.SAVE_ARTICLE, (request, argument) -> {
            INVOCATIONS.add(new Invocation(TelegramHandler.Type.COMMAND, request, argument));
            OPERATION_STARTED.countDown();
            try {
                if (!RELEASE_OPERATION.await(10, SECONDS)) {
                    throw new IllegalStateException("Тест не разблокировал операцию.");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
            return () -> new TelegramOperation.Reply("Результат проверки.", List.of(),
                    List.of("Продолжение результата."), true, List.of(new TelegramApi.MessageEntity("code", 0, 9)));
        });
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
