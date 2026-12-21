package ru.zgys.personalassistant.telegram;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.mail.Inbox;
import ru.zgys.personalassistant.model.LanguageModel;
import ru.zgys.personalassistant.model.LanguageModelFixture;
import ru.zgys.personalassistant.tasks.TaskReminders;
import ru.zgys.personalassistant.tasks.TaskStore;

final class TelegramBotFixture implements AutoCloseable {
    static final TelegramOwner OWNER = new TelegramOwner("workspace-owner", 101, 202);
    static final ObjectMapper JSON = new ObjectMapper();
    static final ResponseCreator SENT = withSuccess("{\"ok\":true,\"result\":{}}", MediaType.APPLICATION_JSON);
    static final String CALDAV_URL = "https://caldav.yandex.ru/calendars/synthetic/events/";

    final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    final MockRestServiceServer server;
    final MockRestServiceServer calendarServer;
    final LanguageModelFixture model = new LanguageModelFixture();
    final TelegramHandler handler;
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());

    TelegramBotFixture(Path database) {
        this(database, Runnable::run);
    }

    TelegramBotFixture(Path database, Inbox inbox) {
        this(database, Runnable::run, System::nanoTime, false, inbox);
    }

    TelegramBotFixture(Path database, Executor worker) {
        this(database, worker, System::nanoTime);
    }

    TelegramBotFixture(Path database, Executor worker, LongSupplier nanos) {
        this(database, worker, nanos, false);
    }

    TelegramBotFixture(Path database, Executor worker, LongSupplier nanos, boolean withCalendar) {
        this(database, worker, nanos, withCalendar, null);
    }

    TelegramBotFixture(Path database, Executor worker, LongSupplier nanos, boolean withCalendar, Inbox inbox) {
        this(database, worker, nanos, withCalendar, inbox, null);
    }

    TelegramBotFixture(Path database, Executor worker, LongSupplier nanos, boolean withCalendar, Inbox inbox,
            Duration briefTimeout) {
        RestClient.Builder client = RestClient.builder().baseUrl("https://telegram.test");
        server = MockRestServiceServer.bindTo(client).build();
        var environment = new MockEnvironment() {
            @Override
            public Map<String, Object> getSystemEnvironment() {
                return withCalendar ? Map.of("CALDAV_LOGIN", "fixture", "CALDAV_APP_PASSWORD", "read-only") : Map.of();
            }
        };
        environment.setProperty("assistant.sqlite.path", database.toString());
        if (briefTimeout != null) {
            environment.setProperty("assistant.brief.collection-timeout", briefTimeout.toString());
        }
        context.setEnvironment(environment);
        context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
        if (withCalendar) {
            environment.setProperty("CALDAV_URL", CALDAV_URL);
            var calendarClient = RestClient.builder();
            calendarServer = MockRestServiceServer.bindTo(calendarClient).build();
            context.addBeanFactoryPostProcessor(
                    beans -> beans.registerSingleton("calDavRestClient", calendarClient.build()));
        } else {
            calendarServer = null;
        }
        var timers = new TelegramConfiguration().telegramOperationTimers();
        context.registerBean("telegramOperationTimers", ScheduledThreadPoolExecutor.class, () -> timers);
        context.registerBean(TelegramApi.class, () -> new TelegramApi(client.build(), OWNER, JSON, nanos, timers));
        context.registerBean(TelegramOwner.class, () -> OWNER);
        context.register(OwnerChatBinding.class);
        context.registerBean(InstantSource.class, () -> now::get);
        context.registerBean(ObjectMapper.class, () -> JSON);
        context.registerBean(LanguageModel.class, model::model);
        if (inbox != null) {
            context.registerBean(Inbox.class, () -> inbox);
        }
        context.registerBean("telegramOperationWorkers", Executor.class, () -> worker);
        context.registerBean("telegramNanoTime", LongSupplier.class, () -> nanos);
        context.scan("ru.zgys.personalassistant.tasks", "ru.zgys.personalassistant.brief",
                "ru.zgys.personalassistant.mail");
        context.refresh();
        handler = context.getBean("addTaskHandler", TelegramHandler.class);
    }

    void send(long updateId, String argument, String reply) {
        sendWithButton(updateId, argument, reply, null);
    }

    void sendWithButton(long updateId, String argument, String reply, String callbackData) {
        expectReply(reply, callbackData, SENT);
        handle(updateId, argument);
        server.verify();
        server.reset();
    }

    void expectReply(String reply, String callbackData, ResponseCreator response) {
        var expectation = server.expect(requestTo("https://telegram.test/sendMessage"))
                .andExpect(jsonPath("$.chat_id").value(202))
                .andExpect(jsonPath("$.text").value(reply));
        if (callbackData != null) {
            expectation.andExpect(jsonPath("$.reply_markup.inline_keyboard[0][0].callback_data")
                    .value(callbackData));
        }
        expectation.andRespond(response);
    }

    void handle(long updateId, String argument) {
        context.getBean(OwnerChatBinding.class).confirm();
        handler.handle().accept(new TelegramHandler.Request(OWNER.id(), updateId), argument);
    }

    void runReminders() {
        context.getBean(TaskReminders.class).sendDueReminders();
    }

    void complete(long updateId, long taskId) {
        expectReply("Задача выполнена.", null, SENT);
        context.getBean("completeTaskHandler", TelegramHandler.class).handle()
                .accept(new TelegramHandler.Request(OWNER.id(), updateId), Long.toString(taskId));
        server.verify();
        server.reset();
    }

    void addMeetingTasks(String ownerId, List<String> tasks) {
        context.getBean(TaskStore.class).addFromMeeting(ownerId, UUID.randomUUID(), tasks, now.get());
    }

    List<JsonNode> summary(long updateId, String argument, int expectedCount) {
        var messages = new ArrayList<JsonNode>();
        server.expect(times(expectedCount), requestTo("https://telegram.test/sendMessage"))
                .andExpect(jsonPath("$.chat_id").value(202))
                .andRespond(request -> {
                    messages.add(JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes()));
                    return SENT.createResponse(request);
                });
        requestSummary(updateId, argument);
        server.verify();
        server.reset();
        return messages;
    }

    CompletableFuture<JsonNode> captureSummary() {
        var sent = new CompletableFuture<JsonNode>();
        server.expect(requestTo("https://telegram.test/sendMessage")).andRespond(request -> {
            sent.complete(JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes()));
            return SENT.createResponse(request);
        });
        return sent;
    }

    void expectPage(String firstButton, ResponseCreator response) {
        server.expect(requestTo("https://telegram.test/sendMessage"))
                .andExpect(jsonPath("$.reply_markup.inline_keyboard[0][0].callback_data").value(firstButton))
                .andRespond(response);
    }

    void markUnimportant(String owner, long updateId, String argument, String reply) {
        expectReply(reply, null, SENT);
        reportUnimportant(owner, updateId, argument);
        server.verify();
        server.reset();
    }

    void reportUnimportant(String owner, long updateId, String argument) {
        context.getBean("mailUnimportantHandler", TelegramHandler.class).handle()
                .accept(new TelegramHandler.Request(owner, updateId), argument);
    }

    void requestSummary(long updateId, String argument) {
        context.getBean("summaryHandler", TelegramHandler.class).handle()
                .accept(new TelegramHandler.Request(OWNER.id(), updateId), argument);
    }

    static final class PausedResponse implements AutoCloseable {
        final CountDownLatch started;
        final CountDownLatch interrupted;
        private final CountDownLatch released = new CountDownLatch(1);

        PausedResponse(int callers) {
            started = new CountDownLatch(callers);
            interrupted = new CountDownLatch(callers);
        }

        void awaitRelease() {
            started.countDown();
            try {
                waitForRelease();
            } catch (InterruptedException ex) {
                interrupted.countDown();
                try {
                    waitForRelease();
                } catch (InterruptedException interruptedAgain) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void waitForRelease() throws InterruptedException {
            if (!released.await(10, SECONDS)) {
                throw new AssertionError("Тест не освободил задержанный ответ.");
            }
        }

        void release() {
            released.countDown();
        }

        @Override
        public void close() {
            release();
        }
    }

    static String event(String uid, String properties) {
        return "BEGIN:VEVENT\nUID:" + uid + "\nDTSTAMP:20261101T120000Z\n" + properties + "\nEND:VEVENT\n";
    }

    static ResponseCreator calendarReport(String... resources) {
        var responses = new StringBuilder();
        for (int i = 0; i < resources.length; i++) {
            responses.append("""
                    <d:response><d:href>/%d.ics</d:href><d:propstat><d:prop><c:calendar-data><![CDATA[BEGIN:VCALENDAR
                    VERSION:2.0
                    PRODID:-//Test//RU
                    %sEND:VCALENDAR
                    ]]></c:calendar-data></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                    """.formatted(i, resources[i]));
        }
        return calendarResponse(responses.toString());
    }

    static ResponseCreator calendarResponse(String responses) {
        return withStatus(HttpStatus.MULTI_STATUS).contentType(MediaType.APPLICATION_XML).body("""
                <d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                %s</d:multistatus>
                """.formatted(responses));
    }

    @Override
    public void close() {
        try (context) {
            server.verify();
            model.verify();
            if (calendarServer != null) {
                calendarServer.verify();
            }
        }
    }
}
