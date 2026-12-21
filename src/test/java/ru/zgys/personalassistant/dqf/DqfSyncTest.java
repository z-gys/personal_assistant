package ru.zgys.personalassistant.dqf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseActions;
import org.springframework.web.client.RestClient;
import ru.zgys.personalassistant.model.LanguageModel;
import ru.zgys.personalassistant.model.LanguageModelFixture;
import ru.zgys.personalassistant.obsidian.DqfFiles;
import ru.zgys.personalassistant.obsidian.MarkdownIndex;
import ru.zgys.personalassistant.telegram.TelegramHandler;
import ru.zgys.personalassistant.telegram.TelegramOperation;
import ru.zgys.personalassistant.websearch.TavilySearch;

class DqfSyncTest {
    private static final String API = "https://api.wiki.yandex.net/v1/pages";
    private static final String ROOT_URL = "https://wiki.yandex.ru/team/dqf/";
    private static final String ROOT = item(10, "team/dqf");
    private static final String TOOLS = item(20, "team/dqf/tools");
    private static final String REVIEW = item(30, "team/dqf/tools/обзор");
    private static final String LIST = "/10/descendants?include_self=true&page_size=100";
    private static final String ROOT_NOTE = "dqf (10).md";
    private static final String TOOLS_NOTE = "tools (20).md";
    private static final String REVIEW_NOTE = "tools/обзор (30).md";

    @TempDir
    Path directory;
    private Path vault;
    private Path copies;
    private Path database;
    private MockRestServiceServer server;
    private DqfSync sync;
    private Instant now = Instant.parse("2026-12-20T23:59:59Z");

    @BeforeEach
    void setUp() throws Exception {
        vault = Files.createDirectory(directory.resolve("vault"));
        copies = vault.resolve("Работа/DQF/Яндекс Вики");
        database = directory.resolve("state.db");
        restart();
    }

    private void restart() throws Exception {
        restart(LocalTime.of(3, 0));
    }

    private void restart(LocalTime syncTime) throws Exception {
        var client = RestClient.builder();
        server = MockRestServiceServer.bindTo(client).build();
        var tree = new WikiTree(client, ROOT_URL + "?from=nav#header", "org", "fixture");
        sync = new DqfSync("owner", tree, new DqfFiles(vault.toString(), ""),
                new DqfStore(database.toString()), () -> now, syncTime);
    }

    @AfterEach
    void verifyRequests() {
        server.verify();
    }

    @Test
    void dailySyncUpdatesAskAtThreeInMoscowAndKeepsTheLastAnswerWhenWikiIsDown() throws Exception {
        var model = new LanguageModelFixture();
        try (var context = new AnnotationConfigApplicationContext()) {
            var json = new ObjectMapper();
            var web = RestClient.builder();
            var webServer = MockRestServiceServer.bindTo(web).build();
            context.setEnvironment(new MockEnvironment().withProperty("assistant.obsidian.path", vault.toString()));
            context.registerBean(ObjectMapper.class, () -> json);
            context.registerBean(LanguageModel.class, model::model);
            context.registerBean(TavilySearch.class, () -> new TavilySearch(web.build(), json, System::nanoTime));
            context.register(MarkdownIndex.class);
            context.scan("ru.zgys.personalassistant.ask");
            context.refresh();
            var ask = context.getBean(TelegramOperation.class);
            assertThat(ask.command()).isEqualTo(TelegramOperation.Command.ASK);
            assertThat(context.getBean(MarkdownIndex.class).search("Выпуск", 6)).isEmpty();
            String first = "Выпуск запланирован на четверг.";
            String updated = "Выпуск перенесли на пятницу.";
            expectAnswer(model, first);
            expectAnswer(model, updated);
            expectAnswer(model, updated);

            sync.syncDue();
            assertThat(copies).doesNotExist();
            now = Instant.parse("2026-12-21T00:00:00Z");
            scheduledTree(120, first);
            sync.syncDue();
            sync.syncDue();
            server.verify();
            assertAnswer(ask, first);

            restart();
            now = Instant.parse("2026-12-21T20:59:00Z");
            sync.syncDue();
            now = Instant.parse("2026-12-21T21:00:00Z");
            sync.syncDue();
            now = Instant.parse("2026-12-22T00:00:00Z");
            scheduledTree(121, updated);
            sync.syncDue();
            server.verify();
            assertAnswer(ask, updated);

            server.reset();
            now = Instant.parse("2026-12-23T00:00:00Z");
            root();
            get(LIST).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
            sync.syncDue();
            server.verify();
            restart();
            sync.syncDue();
            assertAnswer(ask, updated);
            model.verify();
            webServer.verify();
        }
    }

    private void scheduledTree(long revision, String text) {
        root();
        batch("", ROOT + "," + TOOLS, "null");
        details(10, ROOT, 110, "Корень");
        details(20, TOOLS, revision, text);
    }

    private static void expectAnswer(LanguageModelFixture model, String text) {
        model.expectCompletion().andExpect(jsonPath("$.messages[1].content").value(containsString(text)))
                .andRespond(LanguageModelFixture.completion("""
                        {"status":"sufficient","answer":"%s","source_ids":["s1"]}
                        """.formatted(text)));
    }

    private static void assertAnswer(TelegramOperation ask, String text) {
        var response = ask.prepare().apply(new TelegramHandler.Request("owner", 41), "Когда выпуск?").publish();
        assertThat(response.text()).isEqualTo(text + "\n\nИсточники\n1. " + ROOT_URL + "tools/");
    }

    @Test
    void catchesUpOnceAfterTheConfiguredMoscowTime() throws Exception {
        restart(LocalTime.of(1, 15));
        now = Instant.parse("2026-12-21T22:14:00Z");
        sync.syncDue();
        now = Instant.parse("2026-12-21T22:45:00Z");
        scheduledTree(120, "Проверка");
        sync.syncDue();
        now = Instant.parse("2026-12-22T00:00:00Z");
        sync.syncDue();
        assertThat(copies.resolve(TOOLS_NOTE)).content().contains("Проверка");
    }

    @Test
    void completesYesterdaysInterruptedPublicationBeforeTodaysTraversal() throws Exception {
        var blocker = Files.writeString(vault.resolve("Работа"), "Путь занят");
        now = Instant.parse("2026-12-21T00:00:00Z");
        scheduledTree(120, "Первое издание");
        sync.syncDue();
        server.verify();
        assertThat(pending()).isEqualTo(2);
        Files.move(blocker, directory.resolve("blocker"));

        server.reset();
        now = Instant.parse("2026-12-22T00:00:00Z");
        get("?slug=team%2Fdqf&raise_on_redirect=true")
                .andExpect(request -> assertThat(copies.resolve(TOOLS_NOTE)).content().contains("Первое издание"))
                .andRespond(withSuccess(ROOT, MediaType.APPLICATION_JSON));
        batch("", ROOT + "," + TOOLS, "null");
        details(10, ROOT, 110, "Корень");
        details(20, TOOLS, 121, "Второе издание");
        sync.syncDue();
        assertThat(copies.resolve(TOOLS_NOTE)).content().contains("Второе издание");
        assertThat(pending()).isZero();
    }

    @Test
    void readsTheRootAndAllLevelsAcrossShortAndEmptyBatchesBeforePublishing() throws Exception {
        root();
        batch("", ROOT, "\"part+/2=\"");
        batch("&cursor=part%2B%2F2%3D", "", "\"end\"");
        batch("&cursor=end", TOOLS + "," + REVIEW, "null");
        details(10, ROOT, 110, "");
        details(20, TOOLS, 120, "Инструменты");
        detail(30).andExpect(request -> assertThat(copies).doesNotExist())
                .andRespond(withSuccess(page(REVIEW, 130, "Обзор **выпуска**"), MediaType.APPLICATION_JSON));
        sync.sync();

        assertThat(copies.resolve(ROOT_NOTE)).isRegularFile();
        assertThat(copies.resolve(TOOLS_NOTE)).content().contains("Инструменты");
        String url = ROOT_URL + "tools/%D0%BE%D0%B1%D0%B7%D0%BE%D1%80/";
        assertThat(copies.resolve(REVIEW_NOTE)).content().startsWith("---\nwiki_page_id: 30\nlast_revision_id: 130\n")
                .contains("source_url: \"" + url + "\"\n---\n", "Обзор **выпуска**");
        assertThat(state()).containsExactly(new Row(10, 110, ROOT_NOTE, ROOT_URL),
                new Row(20, 120, TOOLS_NOTE, ROOT_URL + "tools/"), new Row(30, 130, REVIEW_NOTE, url));
    }

    @Test
    void aFailedLastReadPreservesThePublishedFilesAndState() throws Exception {
        initialTree();
        var original = state();
        root();
        batch("", ROOT + "," + TOOLS + "," + REVIEW, "null");
        details(10, ROOT, 111, "Изменение");
        details(20, TOOLS, 121, "Новый текст");
        details(30, item(30, "team/dqf/other"), 131, "Расхождение путей");
        assertThatThrownBy(sync::sync).isInstanceOf(IOException.class);
        assertThat(state()).isEqualTo(original);
        assertThat(copies.resolve(ROOT_NOTE)).content().contains("Корень").doesNotContain("Изменение");
        assertThat(copies.resolve(TOOLS_NOTE)).content().contains("Инструменты");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"results\":[]}", "{\"results\":[],\"next_cursor\":\"more\"}",
            "{\"results\":[{\"id\":12,\"slug\":\"team/dqf/../other\"}],\"next_cursor\":null}",
            "{\"results\":[{\"id\":10,\"slug\":\"team/dqf\"}],\"next_cursor\":null}"})
    void rejectsBrokenListingsBeforeWritingAnything(String response) throws Exception {
        root();
        batch("", ROOT, "\"more\"");
        get(LIST + "&cursor=more").andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        assertThatThrownBy(sync::sync).isInstanceOf(IOException.class);
        assertThat(state()).isEmpty();
        assertThat(copies).doesNotExist();
    }

    @Test
    void replacesAnEditedPageAtomicallyAndMovesAnotherByIdWithoutTouchingTheRoot() throws Exception {
        initialTree();
        var originalRoot = Files.createLink(directory.resolve("root"), copies.resolve(ROOT_NOTE));
        var oldTools = Files.createLink(directory.resolve("original"), copies.resolve(TOOLS_NOTE));
        var rootTime = Files.getLastModifiedTime(originalRoot);
        updatedTree();
        sync.sync();

        assertThat(Files.isSameFile(copies.resolve(ROOT_NOTE), originalRoot)).isTrue();
        assertThat(Files.getLastModifiedTime(originalRoot)).isEqualTo(rootTime);
        assertThat(oldTools).content().contains("Инструменты").doesNotContain("Редакция");
        assertThat(Files.isSameFile(oldTools, copies.resolve(TOOLS_NOTE))).isFalse();
        assertThat(copies.resolve(TOOLS_NOTE)).content().contains("last_revision_id: 121", "Редакция");
        assertThat(copies.resolve(REVIEW_NOTE)).doesNotExist();
        assertThat(copies.resolve("archive/review (30).md")).content()
                .contains("wiki_page_id: 30", "last_revision_id: 130", ROOT_URL + "archive/review/", "Обзор");
        assertThat(state()).containsExactly(new Row(10, 110, ROOT_NOTE, ROOT_URL),
                new Row(20, 121, TOOLS_NOTE, ROOT_URL + "tools/"),
                new Row(30, 130, "archive/review (30).md", ROOT_URL + "archive/review/"));
        try (var files = Files.walk(copies)) {
            assertThat(files.filter(Files::isRegularFile)).hasSize(3);
        }
    }

    @Test
    void aLocalEditCannotBeOverwrittenByANewRevision() throws Exception {
        initialTree();
        Files.writeString(copies.resolve(TOOLS_NOTE), "Личные изменения");
        updatedTree();
        assertThatThrownBy(sync::sync).isInstanceOf(IOException.class);
        assertThat(copies.resolve(TOOLS_NOTE)).content().isEqualTo("Личные изменения");
        assertThat(state().get(1).revision()).isEqualTo(120);
        assertThat(copies.resolve(REVIEW_NOTE)).isRegularFile();
    }

    @Test
    void refusesToPublishThroughASymlinkInTheVault() throws Exception {
        var elsewhere = Files.createDirectory(directory.resolve("other"));
        Files.createSymbolicLink(vault.resolve("Работа"), elsewhere);
        root();
        batch("", ROOT, "null");
        details(10, ROOT, 110, "Корень");
        assertThatThrownBy(sync::sync).isInstanceOf(IOException.class);
        assertThat(elsewhere).isEmptyDirectory();
        assertThat(state()).isEmpty();
    }

    @Test
    void restartsBeforeTheFirstFileWithoutCallingWikiAgain() throws Exception {
        Files.writeString(vault.resolve("Работа"), "Путь занят");
        root();
        batch("", ROOT + "," + TOOLS, "null");
        details(10, ROOT, 110, "Корень");
        details(20, TOOLS, 120, "Инструменты");
        assertThatThrownBy(sync::sync).isInstanceOf(IOException.class);
        server.verify();
        assertThat(state()).isEmpty();
        assertThat(pending()).isEqualTo(2);
        Files.move(vault.resolve("Работа"), directory.resolve("blocker"));
        try (var context = new AnnotationConfigApplicationContext()) {
            var environment = new MockEnvironment() {
                @Override
                public Map<String, Object> getSystemEnvironment() {
                    return Map.of("WIKI_ORG_ID", "org", "WIKI_TOKEN", "fixture");
                }
            };
            environment.setProperty("WIKI_ROOT_URL", ROOT_URL);
            environment.setProperty("OWNER_ID", "owner");
            environment.setProperty("assistant.obsidian.path", vault.toString());
            environment.setProperty("assistant.sqlite.path", database.toString());
            context.setEnvironment(environment);
            context.registerBean(InstantSource.class, () -> () -> now);
            context.register(DqfConfiguration.class);
            context.refresh();
            var ready = new ApplicationReadyEvent(new SpringApplication(DqfConfiguration.class),
                    new String[0], context, Duration.ZERO);
            context.publishEvent(ready);
            context.publishEvent(ready);
        }
        assertThat(copies.resolve(ROOT_NOTE)).content().contains("Корень");
        assertThat(copies.resolve(TOOLS_NOTE)).content().contains("Инструменты");
        assertThat(state()).hasSize(2);
        assertThat(pending()).isZero();
    }

    @Test
    void resumesAfterAReplacementAndMoveBeforeTheLastFile() throws Exception {
        initialTree();
        var before = state();
        var moved = item(30, "team/dqf/archive/review");
        var extra = item(40, "team/dqf/next");
        root();
        batch("", ROOT + "," + TOOLS + "," + moved + "," + extra, "null");
        details(10, ROOT, 110, "Корень");
        details(20, TOOLS, 121, "Редакция");
        details(30, moved, 131, "Новый обзор");
        details(40, extra, 140, "Последняя страница");
        var blocker = Files.writeString(copies.resolve("next (40).md"), "Чужой файл");
        assertThatThrownBy(sync::sync).isInstanceOf(IOException.class);
        server.verify();
        assertThat(state()).isEqualTo(before);
        assertThat(pending()).isEqualTo(3);
        assertThat(copies.resolve(REVIEW_NOTE)).isRegularFile();
        assertThat(copies.resolve(TOOLS_NOTE)).content().contains("Редакция");
        var target = copies.resolve("archive/review (30).md");
        var written = Files.createLink(directory.resolve("written"), target);
        assertThat(written).content().contains("Новый обзор", ROOT_URL + "archive/review/");
        Files.move(blocker, directory.resolve("blocker"));
        restart();
        sync.sync();
        assertThat(Files.isSameFile(written, target)).isTrue();
        assertThat(copies.resolve(REVIEW_NOTE)).doesNotExist();
        assertThat(copies.resolve("next (40).md")).content().contains("Последняя страница");
        assertThat(state()).containsExactly(before.getFirst(), new Row(20, 121, TOOLS_NOTE, ROOT_URL + "tools/"),
                new Row(30, 131, "archive/review (30).md", ROOT_URL + "archive/review/"),
                new Row(40, 140, "next (40).md", ROOT_URL + "next/"));
        assertThat(pending()).isZero();
    }

    @Test
    void retriesAfterOldPathRemovalAndRollbackOfTheFinalTransaction() throws Exception {
        initialTree();
        var before = state();
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString());
                var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TRIGGER interrupt_commit BEFORE UPDATE ON dqf_pages WHEN NEW.page_id = 30
                    BEGIN SELECT RAISE(ABORT, 'interrupted'); END
                    """);
            updatedTree();
            assertThatThrownBy(sync::sync).isInstanceOf(SQLException.class);
            server.verify();
            assertThat(copies.resolve(REVIEW_NOTE)).doesNotExist();
            assertThat(state()).isEqualTo(before);
            assertThat(pending()).isEqualTo(2);
            statement.executeUpdate("DROP TRIGGER interrupt_commit");
        }
        restart();
        sync.resume();
        assertThat(state().getLast()).isEqualTo(new Row(30, 130, "archive/review (30).md", ROOT_URL + "archive/review/"));
        assertThat(pending()).isZero();
    }

    private int pending() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString());
                var query = connection.createStatement(); var rows = query.executeQuery(
                        "SELECT COUNT(*) FROM dqf_pending WHERE owner_id = 'owner'")) {
            assertThat(rows.next()).isTrue();
            return rows.getInt(1);
        }
    }

    @Test
    void repeatedOmissionAndANewPageAtTheSameUrlPreserveTheDisputedCopyAcrossRestart() throws Exception {
        initialTree();
        var original = state().getLast();
        var saved = Files.createLink(directory.resolve("saved"), copies.resolve(REVIEW_NOTE));
        for (int pass = 0; pass < 2; pass++) {
            root();
            batch("", ROOT + "," + TOOLS, "null");
            details(10, ROOT, 110, "Корень");
            details(20, TOOLS, 120, "Инструменты");
            sync.sync();
            server.verify();
            assertThat(state().getLast()).isEqualTo(original);
            assertThat(Files.isSameFile(saved, copies.resolve(REVIEW_NOTE))).isTrue();
            restart();
        }
        var replacement = item(40, "team/dqf/tools/обзор");
        root();
        batch("", ROOT + "," + TOOLS + "," + replacement, "null");
        details(10, ROOT, 110, "Корень");
        details(20, TOOLS, 120, "Инструменты");
        details(40, replacement, 140, "Другая страница");
        sync.sync();
        assertThat(state()).hasSize(4).contains(original);
        assertThat(Files.isSameFile(saved, copies.resolve(REVIEW_NOTE))).isTrue();
        assertThat(copies.resolve(REVIEW_NOTE)).content().contains("wiki_page_id: 30", "Обзор");
        assertThat(copies.resolve("tools/обзор (40).md")).content().contains("wiki_page_id: 40", "Другая страница");
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 404, 410})
    void accessFailureOrUnverifiedDeletionKeepsTheLastPublishedVersion(int status) throws Exception {
        initialTree();
        var before = state();
        root();
        batch("", ROOT + "," + TOOLS + "," + REVIEW, "null");
        details(10, ROOT, 110, "Корень");
        details(20, TOOLS, 121, "Новая версия");
        detail(30).andRespond(withStatus(HttpStatus.valueOf(status)).body("wiki_page_delete"));
        assertThatThrownBy(sync::sync).isInstanceOf(IOException.class).hasMessageNotContaining("wiki_page_delete");
        server.verify();
        assertThat(pending()).isZero();
        assertThat(state()).isEqualTo(before);
        assertThat(copies.resolve(REVIEW_NOTE)).content().contains("Обзор");
        assertThat(copies.resolve(TOOLS_NOTE)).content().contains("Инструменты");
        restart();
        updatedTree();
        sync.sync();
        assertThat(state().getLast().path()).isEqualTo("archive/review (30).md");
    }

    @Test
    void incompleteListingAndMoveOutsideDqfCannotRemoveFilesOrContaminateRecovery() throws Exception {
        initialTree();
        var before = state();
        root();
        batch("", ROOT, "\"next\"");
        get(LIST + "&cursor=next").andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(sync::sync).isInstanceOf(IOException.class);
        server.verify();
        server.reset();
        root();
        batch("", ROOT + "," + REVIEW, "null");
        details(10, ROOT, 110, "Корень");
        details(30, item(30, "team/archive/review"), 150, "За пределами дерева");
        assertThatThrownBy(sync::sync).isInstanceOf(IOException.class);
        server.verify();
        assertThat(state()).isEqualTo(before);
        assertThat(pending()).isZero();
        restart();
        sync.resume();
        assertThat(state()).isEqualTo(before);
        assertThat(copies.resolve(REVIEW_NOTE)).content().contains("last_revision_id: 130", "Обзор");
    }

    private void updatedTree() {
        var moved = item(30, "team/dqf/archive/review");
        root();
        batch("", ROOT + "," + TOOLS + "," + moved, "null");
        details(10, ROOT, 110, "Корень");
        details(20, TOOLS, 121, "Редакция");
        details(30, moved, 130, "Обзор");
    }

    private void initialTree() throws Exception {
        root();
        batch("", ROOT + "," + TOOLS + "," + REVIEW, "null");
        details(10, ROOT, 110, "Корень");
        details(20, TOOLS, 120, "Инструменты");
        details(30, REVIEW, 130, "Обзор");
        sync.sync();
        server.verify();
        server.reset();
    }

    private static String item(long id, String slug) {
        return "{\"id\":" + id + ",\"slug\":\"" + slug + "\"}";
    }

    private static String page(String item, long revision, String content) {
        return item.substring(0, item.length() - 1) + ",\"last_revision_id\":" + revision
                + ",\"content\":\"" + content + "\"}";
    }

    private ResponseActions get(String suffix) {
        return server.expect(requestTo(API + suffix)).andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Org-Id", "org")).andExpect(header("Authorization", "OAuth fixture"));
    }

    private void root() {
        get("?slug=team%2Fdqf&raise_on_redirect=true").andRespond(withSuccess(ROOT, MediaType.APPLICATION_JSON));
    }

    private void batch(String suffix, String items, String cursor) {
        get(LIST + suffix).andRespond(withSuccess("{\"results\":[" + items + "],\"next_cursor\":" + cursor + "}",
                MediaType.APPLICATION_JSON));
    }

    private ResponseActions detail(long id) {
        return get("/" + id + "?fields=content,last_revision_id&raise_on_redirect=true");
    }

    private void details(long id, String item, long revision, String content) {
        detail(id).andRespond(withSuccess(page(item, revision, content), MediaType.APPLICATION_JSON));
    }

    private record Row(long id, long revision, String path, String url) {}

    private List<Row> state() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString());
                var query = connection.createStatement(); var rows = query.executeQuery("""
                        SELECT page_id, revision, path, source_url FROM dqf_pages
                        WHERE owner_id = 'owner' ORDER BY page_id
                        """)) {
            var result = new ArrayList<Row>();
            while (rows.next()) {
                result.add(new Row(rows.getLong(1), rows.getLong(2), rows.getString(3), rows.getString(4)));
            }
            return result;
        }
    }
}
