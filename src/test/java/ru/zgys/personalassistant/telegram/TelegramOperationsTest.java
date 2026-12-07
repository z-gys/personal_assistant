package ru.zgys.personalassistant.telegram;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static ru.zgys.personalassistant.model.LinkOperationFixture.completion;
import static ru.zgys.personalassistant.model.LinkOperationFixture.description;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.response.MockRestResponseCreators;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.model.LinkOperationFixture;

@ExtendWith(OutputCaptureExtension.class)
class TelegramOperationsTest {
    @TempDir
    static Path chatDirectory;
    private static final String ARTICLE_URL = "https://example.test/article";
    private static final String PROGRESS = "Ещё работаю над запросом.";
    private static final String TIMEOUT = "Не удалось получить результат вовремя. Попробуйте ещё раз.";
    private static final String FAILURE = "Не удалось выполнить запрос. Попробуйте позже.";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TelegramOwner OWNER = new TelegramOwner("owner", 101, 202);
    private static final TelegramHandler.Request REQUEST = new TelegramHandler.Request("owner", 42);

    @Test
    void offersASectionAndSavesTheDraftAfterRestart(@TempDir Path temp) throws Exception {
        Path vault = Files.createDirectory(temp.resolve("vault"));
        Path section = Files.createDirectory(vault.resolve("Разработка"));
        Path database = temp.resolve("assistant.sqlite3");
        String confirmation;
        try (var article = new LinkOperationFixture(vault, database);
                var telegram = new Fixture(article)) {
            expectAmbiguousArticle(article);
            telegram.route("/save_article " + ARTICLE_URL);
            telegram.runPending();
            assertThat(telegram.messages).containsExactly("Сейчас прочитаю статью.",
                    "Сохранить статью в раздел „Разработка“?");
            assertThat(section).isEmptyDirectory();
            assertThat(database).isRegularFile();
            confirmation = telegram.button("Сохранить в „Разработка“");
        }

        try (var article = new LinkOperationFixture(vault, database);
                var telegram = new Fixture(article)) {
            telegram.route("/save_article " + ARTICLE_URL);
            telegram.runPending();
            assertThat(telegram.button("Сохранить в „Разработка“")).isEqualTo(confirmation);
            telegram.press(43, confirmation);
            assertThat(telegram.answeredCallbacks).containsExactly("click-43");
            telegram.runPending();
            assertThat(telegram.messages).endsWith("Сохранил статью в раздел „Разработка“.");
            assertThat(Files.readString(section.resolve("Проверка копий.md")))
                    .contains("article_telegram_update_id: 42", "Проверяйте резервные копии.");
            telegram.press(43, confirmation);
            telegram.press(44, confirmation);
            telegram.runPending();
            assertThat(telegram.messages).endsWith("Сохранил статью в раздел „Разработка“.",
                    "Статья уже сохранена.", "Статья уже сохранена.");
            try (var files = Files.list(section)) {
                assertThat(files.count()).isEqualTo(1);
            }
        }
    }

    @Test
    void savesToAnotherSectionAfterRestartAndRefreshesRemovedOptions(@TempDir Path temp) throws Exception {
        Path vault = Files.createDirectory(temp.resolve("vault"));
        Path first = Files.createDirectories(vault.resolve("Аналитика/Заметки"));
        Path second = Files.createDirectories(vault.resolve("Разработка/Заметки"));
        Path database = temp.resolve("assistant.sqlite3");
        String oldChoice;
        try (var article = new LinkOperationFixture(vault, database); var telegram = new Fixture(article)) {
            expectAmbiguousArticle(article);
            telegram.route("/save_article " + ARTICLE_URL);
            telegram.runPending();
            telegram.press(43, telegram.button("Другой раздел"));
            telegram.runPending();
            assertThat(telegram.messages.getLast()).isEqualTo("Выберите раздел для статьи.");
            oldChoice = telegram.button("Аналитика / Заметки");
            assertThat(telegram.button("Разработка / Заметки")).isNotEqualTo(oldChoice);
        }

        Files.delete(first);
        try (var article = new LinkOperationFixture(vault, database); var telegram = new Fixture(article)) {
            telegram.press(44, oldChoice.substring(0, oldChoice.lastIndexOf(':') + 1) + "s999");
            telegram.runPending();
            assertThat(telegram.messages).containsExactly("Это действие больше недоступно.");
            telegram.press(45, oldChoice);
            telegram.runPending();
            assertThat(telegram.messages).endsWith("Этот раздел недоступен. Выберите другой.");
            assertThat(first).doesNotExist();
            assertThat(second).isEmptyDirectory();
            String newChoice = telegram.button("Разработка / Заметки");
            assertThat(newChoice.getBytes(UTF_8).length).isBetween(1, 64);
            telegram.press(46, newChoice);
            telegram.runPending();
            assertThat(telegram.messages).endsWith("Сохранил статью в раздел „Разработка / Заметки“.");
            assertThat(second.resolve("Проверка копий.md")).isRegularFile();
        }
    }

    @Test
    void showsTheRemainingSectionsOnTheNextPage(@TempDir Path vault) throws Exception {
        for (int i = 1; i <= 11; i++) {
            Files.createDirectory(vault.resolve("Раздел %02d".formatted(i)));
        }
        try (var article = new LinkOperationFixture(vault); var telegram = new Fixture(article)) {
            expectAmbiguousArticle(article);
            telegram.route("/save_article " + ARTICLE_URL);
            telegram.runPending();
            telegram.press(43, telegram.button("Другой раздел"));
            telegram.runPending();
            telegram.press(44, telegram.button("Далее"));
            telegram.runPending();
            telegram.press(45, telegram.button("Раздел 11"));
            telegram.runPending();
            assertThat(telegram.messages).endsWith("Сохранил статью в раздел „Раздел 11“.");
            assertThat(vault.resolve("Раздел 11/Проверка копий.md")).isRegularFile();
        }
    }

    @Test
    void waitsForTheOwnerAndRejectsPublicationAtTheSeparateCallbackDeadline(@TempDir Path vault) throws Exception {
        Path section = Files.createDirectory(vault.resolve("Разработка"));
        var properties = Map.<String, Object>of("telegram.operations.link-timeout", "PT1S");
        try (var article = new LinkOperationFixture(vault); var telegram = new Fixture(properties, article)) {
            expectAmbiguousArticle(article);
            telegram.route("/save_article " + ARTICLE_URL);
            telegram.runPending();
            String confirmation = telegram.button("Сохранить в „Разработка“");
            telegram.advance(Duration.ofHours(1));
            telegram.runPending();
            assertThat(telegram.messages).hasSize(2);

            telegram.beforeCallbackWrite = () -> telegram.timers.now += Duration.ofSeconds(1).toNanos();
            telegram.press(43, confirmation);
            telegram.runPending();
            assertThat(telegram.messages).endsWith(TIMEOUT);
            assertThat(section).isEmptyDirectory();

            telegram.beforeCallbackWrite = () -> {};
            telegram.press(44, confirmation);
            telegram.runPending();
            assertThat(telegram.messages).endsWith(TIMEOUT, "Сохранил статью в раздел „Разработка“.");
            assertThat(section.resolve("Проверка копий.md")).isRegularFile();
        }
    }

    @Test
    void recognizesThePublishedNoteIfWritingTheCompletionToSqliteFailed(@TempDir Path temp) throws Exception {
        Path vault = Files.createDirectory(temp.resolve("vault"));
        Path section = Files.createDirectory(vault.resolve("Разработка"));
        Path database = temp.resolve("assistant.sqlite3");
        String confirmation;
        try (var article = new LinkOperationFixture(vault, database); var telegram = new Fixture(article)) {
            expectAmbiguousArticle(article);
            telegram.route("/save_article " + ARTICLE_URL);
            telegram.runPending();
            confirmation = telegram.button("Сохранить в „Разработка“");
            databaseChange(database, """
                    CREATE TRIGGER reject_completion BEFORE UPDATE ON article_drafts
                    BEGIN SELECT RAISE(FAIL, 'test failure'); END
                    """);
            telegram.press(43, confirmation);
            telegram.runPending();
            assertThat(telegram.messages).endsWith(FAILURE);
        }

        Path note = section.resolve("Проверка копий.md");
        String edited = Files.readString(note).replace(ARTICLE_URL, "https://example.test/updated");
        Files.writeString(note, edited);
        databaseChange(database, "DROP TRIGGER reject_completion");
        try (var article = new LinkOperationFixture(vault, database); var telegram = new Fixture(article)) {
            telegram.press(43, confirmation);
            telegram.runPending();
            assertThat(telegram.messages).containsExactly("Статья уже сохранена.");
            assertThat(Files.readString(note)).isEqualTo(edited);
            try (var notes = Files.list(section)) {
                assertThat(notes.count()).isEqualTo(1);
            }
        }
    }

    private static void databaseChange(Path database, String sql) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString());
                var statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void expectAmbiguousArticle(LinkOperationFixture article) {
        article.expectSource(ARTICLE_URL).andRespond(withSuccess("Verifies backups.", MediaType.TEXT_PLAIN));
        article.expectCompletion().andRespond(completion("""
                {"status":"ambiguous","section_id":"s1","title":"Проверка копий",
                 "key_points":["Проверяйте резервные копии."]}
                """));
    }

    @ParameterizedTest
    @EnumSource(TelegramOperation.Command.class)
    void confirmsOnlyAfterTelegramAcknowledgesAndMeasuresTheOneSecondBoundary(
            TelegramOperation.Command command, CapturedOutput output) throws Exception {
        CommandExample example = example(command);
        for (int milliseconds : List.of(1000, 1001)) {
            AtomicInteger preparations = new AtomicInteger();
            AtomicInteger writes = new AtomicInteger();
            try (Fixture fixture = new Fixture(new TelegramOperation(command, (request, argument) -> {
                assertThat(request).isEqualTo(REQUEST);
                assertThat(argument).isEqualTo(example.argument());
                preparations.incrementAndGet();
                return () -> {
                    writes.incrementAndGet();
                    return new TelegramOperation.Reply("Готово.");
                };
            }))) {
                fixture.onSend = () -> {
                    assertThat(preparations).hasValue(0);
                    fixture.advance(Duration.ofMillis(milliseconds - 200L));
                };
                fixture.route(example.input());
                fixture.advance(Duration.ofMillis(200)); // Ожидание в очереди тоже входит в порог.
                assertThat(fixture.messages).isEmpty();
                fixture.runNext();
                assertThat(fixture.messages).containsExactly(example.confirmation());
                assertThat(preparations).hasValue(0);
                assertThat(writes).hasValue(0);
                assertThat(output.getAll().contains("Подтверждение /" + command.route + " превысило 1000 мс"))
                        .isEqualTo(milliseconds == 1001);
                fixture.onSend = () -> {};
                fixture.runNext();
                assertThat(preparations).hasValue(1);
                assertThat(writes).hasValue(1);
                assertThat(fixture.messages).containsExactly(example.confirmation(), "Готово.");
                fixture.advance(Duration.ofMinutes(10));
                fixture.runPending();
                assertThat(fixture.messages).hasSize(2);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(TelegramOperation.Command.class)
    void reportsEveryThirtySecondsAndDropsAResultThatArrivesAfterTheDefaultDeadline(
            TelegramOperation.Command command) throws Exception {
        CommandExample example = example(command);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        try (Fixture fixture = new Fixture(new TelegramOperation(command, (request, argument) -> {
            started.countDown();
            awaitDespiteInterrupt(release, interrupted);
            return () -> {
                writes.incrementAndGet();
                return new TelegramOperation.Reply("Поздний результат.");
            };
        }))) {
            fixture.route(example.input());
            fixture.runNext();
            Thread preparation = Thread.startVirtualThread(fixture.workers.getQueue().remove());
            try {
                assertThat(started.await(5, SECONDS)).isTrue();
                int progressCount = command == TelegramOperation.Command.ASK ? 4 : 9;
                for (int tick = 1; tick <= progressCount; tick++) {
                    fixture.advance(Duration.ofSeconds(30).minusNanos(1));
                    fixture.runPending();
                    assertThat(fixture.messages).hasSize(tick);
                    fixture.advance(Duration.ofNanos(1));
                    fixture.runPending();
                    assertThat(fixture.messages).hasSize(tick + 1).last().isEqualTo(PROGRESS);
                }
                fixture.advance(Duration.ofSeconds(30).minusNanos(1));
                fixture.runPending();
                assertThat(fixture.messages).hasSize(1 + progressCount);
                fixture.advance(Duration.ofNanos(1));
                fixture.runPending();
                assertThat(fixture.messages).hasSize(2 + progressCount).last().isEqualTo(TIMEOUT);
                assertThat(interrupted.await(5, SECONDS)).isTrue();
            } finally {
                release.countDown();
                assertThat(preparation.join(Duration.ofSeconds(5))).isTrue();
            }
            fixture.advance(Duration.ofMinutes(10));
            fixture.runPending();
            assertThat(writes).hasValue(0);
            assertThat(fixture.messages).doesNotContain("Поздний результат.").last().isEqualTo(TIMEOUT);
            assertThat(fixture.messages.stream().filter(TIMEOUT::equals)).hasSize(1);
        }
    }

    @Test
    void timesOutWhileTheReadyToolIsWaitingForTheFileWriter(@TempDir Path vault) throws Exception {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), "Исходный документ.");
        String url = "https://example.test/tool";
        try (var tool = new LinkOperationFixture(vault);
                var bot = new Fixture(Map.of("telegram.operations.link-timeout", "PT1S"),
                        tool.operation(TelegramOperation.Command.SAVE_TOOL))) {
            tool.expectSource(url).andRespond(withSuccess("Verifies backups.", MediaType.TEXT_PLAIN));
            tool.expectCompletion().andRespond(description("Проверяет резервные копии."));
            Thread preparation;
            synchronized (tool.toolLinks()) {
                bot.route("/save_tool " + url);
                bot.runNext();
                preparation = Thread.startVirtualThread(bot.workers.getQueue().remove());
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                        .until(() -> preparation.getState() == Thread.State.BLOCKED);
                bot.advance(Duration.ofSeconds(1));
                bot.runPending();
            }
            assertThat(preparation.join(Duration.ofSeconds(5))).isTrue();
            assertThat(bot.messages).containsExactly("Посмотрю, что это за инструмент.", TIMEOUT);
            assertThat(Files.readString(note)).isEqualTo("Исходный документ.");
        }
    }

    @Test
    void savesThroughTheRouterOnlyWhenTheDescriptionArrivesBeforeTheDeadline(@TempDir Path vault) throws Exception {
        String old = "# Полезные ссылки\n";
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), old);
        String url = "https://example.test/tool";
        String command = "/save_tool " + url;
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        try (var tool = new LinkOperationFixture(vault);
                var telegram = new Fixture(Map.of("telegram.operations.link-timeout", "PT1S"),
                        tool.operation(TelegramOperation.Command.SAVE_TOOL))) {
            tool.expectSource(url).andRespond(withSuccess("Verifies backups.", MediaType.TEXT_PLAIN));
            tool.expectSource(url).andRespond(withSuccess("Verifies backups.", MediaType.TEXT_PLAIN));
            var result = description("Проверяет резервные копии.");
            tool.expectCompletion().andRespond(request -> {
                started.countDown();
                awaitDespiteInterrupt(release, interrupted);
                return result.createResponse(request);
            });
            tool.expectCompletion().andRespond(result);

            telegram.route(command);
            telegram.runNext();
            assertThat(telegram.messages).containsExactly("Посмотрю, что это за инструмент.");
            Thread preparation = Thread.startVirtualThread(telegram.workers.getQueue().remove());
            try {
                assertThat(started.await(5, SECONDS)).isTrue();
                telegram.advance(Duration.ofSeconds(1));
                telegram.runPending();
                assertThat(telegram.messages).endsWith(TIMEOUT);
                assertThat(interrupted.await(5, SECONDS)).isTrue();
            } finally {
                release.countDown();
                assertThat(preparation.join(Duration.ofSeconds(5))).isTrue();
            }
            assertThat(Files.readString(note)).isEqualTo(old);
            assertThat(telegram.messages).hasSize(2);

            telegram.route(command);
            telegram.runPending();
            assertThat(telegram.messages).endsWith("Посмотрю, что это за инструмент.",
                    "Добавил инструмент в «Полезные ссылки».");
            assertThat(Files.readString(note)).contains("- <" + url + "> — Проверяет резервные копии.");
        }
    }

    @Test
    void savesAnArticleThroughTelegramOnlyIfTheSummaryArrivesBeforeTheDeadline(@TempDir Path vault) throws Exception {
        Path section = Files.createDirectory(vault.resolve("Разработка"));
        String url = "https://example.test/article";
        String command = "/save_article " + url;
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);

        try (var article = new LinkOperationFixture(vault);
                var telegram = new Fixture(Map.of("telegram.operations.link-timeout", "PT1S"),
                        article.operation(TelegramOperation.Command.SAVE_ARTICLE))) {
            article.expectSource(url).andRespond(withSuccess("Verifies backups.", MediaType.TEXT_PLAIN));
            article.expectSource(url).andRespond(withSuccess("Verifies backups.", MediaType.TEXT_PLAIN));
            var result = completion("""
                    {"status":"selected","section_id":"s1","title":"Проверка копий",
                     "key_points":["Проверяйте резервные копии."]}
                    """);
            article.expectCompletion().andRespond(request -> {
                started.countDown();
                awaitDespiteInterrupt(release, interrupted);
                return result.createResponse(request);
            });
            article.expectCompletion().andRespond(result);

            telegram.route(command);
            telegram.runNext();
            assertThat(telegram.messages).containsExactly("Сейчас прочитаю статью.");
            Thread preparation = Thread.startVirtualThread(telegram.workers.getQueue().remove());
            try {
                assertThat(started.await(5, SECONDS)).isTrue();
                telegram.advance(Duration.ofSeconds(1));
                telegram.runPending();
                assertThat(interrupted.await(5, SECONDS)).isTrue();
            } finally {
                release.countDown();
                assertThat(preparation.join(Duration.ofSeconds(5))).isTrue();
            }
            assertThat(telegram.messages).containsExactly("Сейчас прочитаю статью.", TIMEOUT);
            assertThat(section).isEmptyDirectory();

            telegram.route(command);
            telegram.runPending();
            assertThat(telegram.messages).endsWith("Сейчас прочитаю статью.", "Сохранил статью в Obsidian.");
            assertThat(section.resolve("Проверка копий.md")).isRegularFile();
        }
    }

    @ParameterizedTest
    @EnumSource(TelegramOperation.Command.class)
    void usesConfiguredProgressAndSeparateTimeoutsEvenWhenTheTimerRunsLate(TelegramOperation.Command command)
            throws Exception {
        CommandExample example = example(command);
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<ManualTimers> fixtureClock = new AtomicReference<>();
        Map<String, Object> properties = Map.of(
                "telegram.operations.progress-interval", "PT0.5S",
                "telegram.operations.ask-timeout", "PT1S",
                "telegram.operations.link-timeout", "PT2S");
        try (Fixture fixture = new Fixture(properties, new TelegramOperation(command, (request, argument) -> {
            long remainder = command == TelegramOperation.Command.ASK ? 500 : 1500;
            fixtureClock.get().now += Duration.ofMillis(remainder).toNanos();
            return () -> {
                writes.incrementAndGet();
                return new TelegramOperation.Reply("Поздний результат.");
            };
        }))) {
            fixtureClock.set(fixture.timers);
            fixture.route(example.input());
            fixture.runNext();
            Runnable preparation = fixture.workers.getQueue().remove();

            fixture.advance(Duration.ofMillis(500));
            fixture.runPending();
            assertThat(fixture.messages).containsExactly(example.confirmation(), PROGRESS);
            preparation.run(); // Результат готов ровно в момент дедлайна, таймер ещё не обработан.
            fixture.timers.runDue();
            fixture.runPending();
            assertThat(writes).hasValue(0);
            assertThat(fixture.messages).containsExactly(example.confirmation(), PROGRESS, TIMEOUT);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /ask                                                  | Напишите вопрос после /ask.
            /save_tool example.org/tool                            | Отправьте одну ссылку с http:// или https:// в начале. Например, /save_tool https://example.org/tool
            /save_tool ftp://example.org/tool                      | Отправьте одну ссылку с http:// или https:// в начале. Например, /save_tool https://example.org/tool
            /save_article https://example.org/a https://example.org/b | Отправьте одну ссылку с http:// или https:// в начале. Например, /save_article https://example.org/article
            /save_article https:///article                         | Отправьте одну ссылку с http:// или https:// в начале. Например, /save_article https://example.org/article
            """)
    void rejectsInvalidArgumentsBeforeConfirming(String input, String reply) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.route(input);
            fixture.advance(Duration.ofMinutes(10));
            assertThat(fixture.workers.getQueue()).isEmpty();
            assertThat(fixture.messages).containsExactly(reply);
        }
    }

    @Test
    void reportsNetworkFailureAndStopsProgress() throws Exception {
        try (Fixture fixture = new Fixture(new TelegramOperation(TelegramOperation.Command.ASK,
                (request, argument) -> {
                    throw new ResourceAccessException("Синтетический сетевой сбой", new IOException());
                }))) {
            fixture.route("/ask Где заметка?");
            fixture.runPending();
            fixture.advance(Duration.ofMinutes(10));
            fixture.runPending();
            assertThat(fixture.messages).containsExactly("Сейчас поищу.", FAILURE);
        }
    }

    @Test
    void skipsPreparationAndProgressThatWereStillQueuedAtTheDeadline() {
        AtomicInteger preparations = new AtomicInteger();
        try (Fixture fixture = new Fixture(new TelegramOperation(TelegramOperation.Command.ASK,
                (request, argument) -> {
                    preparations.incrementAndGet();
                    return () -> new TelegramOperation.Reply("Готово.");
                }))) {
            fixture.route("/ask Где заметка?");
            fixture.runNext();
            fixture.advance(Duration.ofSeconds(30)); // Сообщение о прогрессе уже поставлено в очередь.
            assertThat(fixture.workers.getQueue()).hasSize(2);
            fixture.advance(Duration.ofMinutes(2));
            fixture.runPending();
            assertThat(preparations).hasValue(0);
            assertThat(fixture.messages).containsExactly("Сейчас поищу.", TIMEOUT);
        }
    }

    @Test
    void retriesOnlyRejectedPagesAndStartsTheOperationOnceAfterAcknowledgment() {
        var preparations = new AtomicInteger();
        var publications = new AtomicInteger();
        try (Fixture bot = new Fixture(new TelegramOperation(TelegramOperation.Command.ASK, (request, argument) -> {
            preparations.incrementAndGet();
            return () -> {
                publications.incrementAndGet();
                return new TelegramOperation.Reply("Ответ.", List.of(), List.of("Источник."), true, List.of());
            };
        }))) {
            bot.onSend = () -> bot.sendStatus = switch (bot.messages.size()) {
                case 1, 4 -> HttpStatus.TOO_MANY_REQUESTS;
                default -> HttpStatus.OK;
            };
            bot.route("/ask Где заметка?");
            bot.runPending();
            bot.advance(Duration.ofSeconds(2));
            bot.runPending();
            assertThat(preparations).hasValue(0);
            bot.advance(Duration.ofSeconds(1));
            bot.runPending();
            assertThat(bot.messages).containsExactly("Сейчас поищу.", "Сейчас поищу.", "Ответ.", "Источник.");
            bot.advance(Duration.ofSeconds(3));
            bot.runPending();
            assertThat(bot.messages).containsExactly("Сейчас поищу.", "Сейчас поищу.", "Ответ.", "Источник.", "Источник.");
            assertThat(preparations).hasValue(1);
            assertThat(publications).hasValue(1);
        }
    }

    @Test
    void doesNotPrepareWhenTheFirstMessageFails() throws Exception {
        AtomicInteger preparations = new AtomicInteger();
        try (Fixture fixture = new Fixture(new TelegramOperation(TelegramOperation.Command.ASK,
                (request, argument) -> {
                    preparations.incrementAndGet();
                    return () -> new TelegramOperation.Reply("Готово.");
                }))) {
            fixture.sendStatus = HttpStatus.SERVICE_UNAVAILABLE;
            fixture.route("/ask Где заметка?");
            fixture.runPending();
            fixture.advance(Duration.ofMinutes(10));
            fixture.runPending();
            assertThat(preparations).hasValue(0);
            assertThat(fixture.messages).containsExactly("Сейчас поищу.");
        }
    }

    @Test
    void explainsWhenTheScenarioIsNotRegistered() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.route("/save_tool https://example.org/tool");
            fixture.runPending();
            assertThat(fixture.messages).containsExactly("Посмотрю, что это за инструмент.",
                    "Сценарий пока недоступен.");
        }
    }

    private static void awaitDespiteInterrupt(CountDownLatch release, CountDownLatch interrupted) {
        while (true) {
            try {
                release.await();
                return;
            } catch (InterruptedException ex) {
                interrupted.countDown();
            }
        }
    }

    private static CommandExample example(TelegramOperation.Command command) {
        return switch (command) {
            case ASK -> new CommandExample("/ask@Assistant_Bot  Где заметка?\nВ какой папке?  ",
                    "Где заметка?\nВ какой папке?", "Сейчас поищу.");
            case SAVE_TOOL -> new CommandExample("/save_tool https://example.org/tool",
                    "https://example.org/tool", "Посмотрю, что это за инструмент.");
            case SAVE_ARTICLE -> new CommandExample("/save_article HTTP://пример.рф/article",
                    "HTTP://пример.рф/article", "Сейчас прочитаю статью.");
        };
    }

    private record CommandExample(String input, String argument, String confirmation) {}

    private static class Fixture implements AutoCloseable {
        final ManualTimers timers = new ManualTimers();
        final ManualWorkers workers = new ManualWorkers();
        final List<String> messages = new ArrayList<>();
        final List<JsonNode> keyboards = new ArrayList<>();
        final List<String> answeredCallbacks = new ArrayList<>();
        Runnable onSend = () -> {};
        Runnable beforeCallbackWrite = () -> {};
        HttpStatus sendStatus = HttpStatus.OK;
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final TelegramRouter router;

        Fixture(TelegramOperation... operations) {
            this(Map.of(), operations);
        }

        Fixture(Map<String, Object> properties, TelegramOperation... operations) {
            this(properties, null, operations);
        }

        Fixture(LinkOperationFixture links) {
            this(Map.of(), links);
        }

        Fixture(Map<String, Object> properties, LinkOperationFixture links) {
            this(properties, links, links.operation(TelegramOperation.Command.SAVE_ARTICLE));
        }

        private Fixture(Map<String, Object> properties, LinkOperationFixture links, TelegramOperation... operations) {
            RestClient.Builder client = RestClient.builder().baseUrl("https://telegram.invalid");
            MockRestServiceServer server = MockRestServiceServer.bindTo(client).ignoreExpectOrder(true).build();
            server.expect(ExpectedCount.manyTimes(), requestTo("https://telegram.invalid/sendMessage"))
                    .andRespond(request -> {
                        var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                        assertThat(body.path("chat_id").asLong()).isEqualTo(OWNER.chatId());
                        messages.add(body.path("text").asText());
                        keyboards.add(body.at("/reply_markup/inline_keyboard"));
                        onSend.run();
                        return MockRestResponseCreators.withStatus(sendStatus)
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(sendStatus == HttpStatus.TOO_MANY_REQUESTS
                                        ? "{\"ok\":false,\"parameters\":{\"retry_after\":3}}" : """
                                        {"ok":true,"result":{"message_id":1}}
                                        """)
                                .createResponse(request);
                    });
            server.expect(ExpectedCount.manyTimes(), requestTo("https://telegram.invalid/answerCallbackQuery"))
                    .andRespond(request -> {
                        var body = JSON.readTree(((MockClientHttpRequest) request).getBodyAsBytes());
                        answeredCallbacks.add(body.path("callback_query_id").asText());
                        return withSuccess("{\"ok\":true,\"result\":true}", MediaType.APPLICATION_JSON)
                                .createResponse(request);
                    });

            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test-timings", properties));
            context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("chat-database",
                    Map.of("assistant.sqlite.path", chatDirectory.resolve("chats.sqlite").toString())));
            context.register(OwnerChatBinding.class);
            context.registerBean(TelegramApi.class, () -> new TelegramApi(client.build(), OWNER, JSON, () -> timers.now, timers));
            context.registerBean(TelegramOwner.class, () -> OWNER);
            context.registerBean("telegramNanoTime", LongSupplier.class, () -> () -> timers.now);
            context.registerBean("telegramOperationWorkers", ExecutorService.class, () -> workers);
            context.registerBean("telegramOperationTimers", ScheduledThreadPoolExecutor.class, () -> timers);
            for (TelegramOperation operation : operations) {
                context.registerBean(operation.command().route, TelegramOperation.class, () -> operation);
            }
            if (links != null) {
                for (TelegramOperation.Callback callback : links.callbacks()) {
                    var observed = new TelegramOperation.Callback(callback.action(), (request, argument) -> {
                        var result = callback.prepare().apply(request, argument);
                        return TelegramOperation.PreparedResult.guarded(beforeWrite -> result.publish(() -> {
                            beforeCallbackWrite.run();
                            beforeWrite.run();
                        }));
                    });
                    context.registerBean(callback.action(), TelegramOperation.Callback.class, () -> observed);
                }
            }
            context.register(TelegramRouter.class, TelegramOperations.class);
            context.refresh();
            router = context.getBean(TelegramRouter.class);
        }

        void route(String text) {
            var update = JSON.createObjectNode();
            var message = update.putObject("message").put("text", text);
            message.putObject("from").put("id", OWNER.userId());
            message.putObject("chat").put("type", "private").put("id", OWNER.chatId());
            router.route(update, REQUEST.updateId(), "assistant_bot", timers.now);
        }

        void press(long updateId, String data) {
            var update = JSON.createObjectNode();
            var callback = update.putObject("callback_query").put("id", "click-" + updateId).put("data", data);
            callback.putObject("from").put("id", OWNER.userId());
            callback.putObject("message").putObject("chat").put("type", "private").put("id", OWNER.chatId());
            router.route(update, updateId, "assistant_bot", timers.now);
        }

        String button(String label) {
            for (JsonNode row : keyboards.getLast()) {
                for (JsonNode button : row) {
                    if (label.equals(button.path("text").asText())) {
                        return button.path("callback_data").asText();
                    }
                }
            }
            throw new AssertionError("Не найдена кнопка: " + label);
        }

        void runNext() {
            workers.getQueue().remove().run();
        }

        void runPending() {
            Runnable task;
            while ((task = workers.getQueue().poll()) != null) {
                task.run();
            }
        }

        void advance(Duration duration) {
            timers.now += duration.toNanos();
            timers.runDue();
        }

        @Override
        public void close() {
            context.close();
            workers.shutdownNow();
            timers.shutdownNow();
        }
    }

    private static class ManualWorkers extends ThreadPoolExecutor {
        ManualWorkers() {
            super(0, 1, 0, SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        public void execute(Runnable command) {
            getQueue().add(command);
        }
    }

    private static class ManualTimers extends ScheduledThreadPoolExecutor {
        private final List<Timer> scheduled = new ArrayList<>();
        volatile long now;

        ManualTimers() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            Timer timer = new Timer(command, now + unit.toNanos(delay));
            scheduled.add(timer);
            return timer;
        }

        void runDue() {
            List<Timer> due = scheduled.stream()
                    .filter(timer -> timer.deadline <= now)
                    .sorted(Comparator.comparingLong(timer -> timer.deadline))
                    .toList();
            scheduled.removeAll(due);
            due.forEach(Timer::run);
        }

        private class Timer extends FutureTask<Void> implements ScheduledFuture<Void> {
            private final long deadline;

            Timer(Runnable task, long deadline) {
                super(task, null);
                this.deadline = deadline;
            }

            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(deadline - now, NANOSECONDS);
            }

            @Override
            public int compareTo(Delayed other) {
                return Long.compare(getDelay(NANOSECONDS), other.getDelay(NANOSECONDS));
            }
        }
    }
}
