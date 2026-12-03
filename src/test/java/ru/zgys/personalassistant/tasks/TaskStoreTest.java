package ru.zgys.personalassistant.tasks;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static ru.zgys.personalassistant.tasks.TaskStore.Completion.ALREADY_COMPLETED;
import static ru.zgys.personalassistant.tasks.TaskStore.Completion.COMPLETED;
import static ru.zgys.personalassistant.tasks.TaskStore.Completion.UNAVAILABLE;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskStoreTest {
    private static final String OWNER = "workspace-owner";
    private static final Instant CREATED_AT = Instant.parse("2026-11-29T08:00:00Z");
    private static final Instant PAST_DUE = Instant.parse("2026-11-29T15:00:00Z");
    private static final Instant COMPLETED_AT = Instant.parse("2026-11-30T08:00:00Z");

    @TempDir
    Path directory;

    @Test
    void migratesExistingTasksAndKeepsOnlyOpenTasksOfTheOwnerInTheCurrentList() throws Exception {
        Path database = directory.resolve("tasks.sqlite3");
        createSession13Database(database);
        var store = new TaskStore(database.toString());
        var existingTask = new TaskStore.OpenTask(42, "Задача из сессии 13", PAST_DUE);
        assertThat(store.openTasks(OWNER)).containsExactly(existingTask);
        assertThat(store.addFromTelegram(OWNER, 12, "Задача из сессии 13", CREATED_AT, PAST_DUE)).isEqualTo(42);

        long overdueId = store.addFromTelegram(OWNER, 13, "Просроченная задача", CREATED_AT, PAST_DUE);
        long foreignId = store.addFromTelegram("other-owner", 14, "Чужая задача", CREATED_AT, null);
        long noDueId = store.addFromTelegram(OWNER, 15, "Задача без срока", CREATED_AT, null);
        assertThat(store.completeFromTelegram(OWNER, foreignId, 16, COMPLETED_AT)).isEqualTo(UNAVAILABLE);
        assertThat(store.completeFromTelegram(OWNER, 42, 17, COMPLETED_AT)).isEqualTo(COMPLETED);

        var restarted = new TaskStore(database.toString());
        assertThat(restarted.completeFromTelegram(OWNER, 42, 17, COMPLETED_AT.plusSeconds(10)))
                .isEqualTo(ALREADY_COMPLETED);
        assertThat(restarted.completeFromTelegram(OWNER, 42, 18, COMPLETED_AT.plusSeconds(20)))
                .isEqualTo(ALREADY_COMPLETED);
        assertThat(restarted.openTasks(OWNER)).containsExactly(
                new TaskStore.OpenTask(overdueId, "Просроченная задача", PAST_DUE),
                new TaskStore.OpenTask(noDueId, "Задача без срока", null));
        assertThat(restarted.openTasks("other-owner"))
                .containsExactly(new TaskStore.OpenTask(foreignId, "Чужая задача", null));
        assertThat(completion(database, 42)).isEqualTo(new CompletionStamp(COMPLETED_AT, 17));
    }

    @Test
    void concurrentClicksPersistOnlyTheWinningTimestampAndUpdateId() throws Exception {
        Path database = directory.resolve("tasks.sqlite3");
        var store = new TaskStore(database.toString());
        long taskId = store.addFromTelegram(OWNER, 12, "Подготовить демо", CREATED_AT, null);
        Instant secondTime = COMPLETED_AT.plusSeconds(1);
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                start.await();
                return store.completeFromTelegram(OWNER, taskId, 13, COMPLETED_AT);
            });
            var second = workers.submit(() -> {
                start.await();
                return store.completeFromTelegram(OWNER, taskId, 14, secondTime);
            });
            start.countDown();
            var firstOutcome = first.get(5, SECONDS);
            assertThat(second.get(5, SECONDS)).isNotEqualTo(firstOutcome).isIn(COMPLETED, ALREADY_COMPLETED);
            assertThat(firstOutcome).isIn(COMPLETED, ALREADY_COMPLETED);
            CompletionStamp expected = firstOutcome == COMPLETED
                    ? new CompletionStamp(COMPLETED_AT, 13) : new CompletionStamp(secondTime, 14);
            assertThat(completion(database, taskId)).isEqualTo(expected);
        }
    }

    @Test
    void migratedDatabaseKeepsMeetingTasksInTheSameListAndPreservesClosureOnRetry() throws Exception {
        Path database = directory.resolve("tasks.sqlite3");
        createSession13Database(database);
        var store = new TaskStore(database.toString());
        UUID importId = UUID.randomUUID();
        List<String> actions = List.of("Подготовить демо.", "Сверить список.");

        store.addFromMeeting(OWNER, importId, actions, CREATED_AT);
        var open = store.openTasks(OWNER);
        assertThat(open).extracting(TaskStore.OpenTask::text)
                .containsExactly("Задача из сессии 13", "Подготовить демо.", "Сверить список.");
        long closedId = open.get(1).id();
        assertThat(store.completeFromTelegram(OWNER, closedId, 73, COMPLETED_AT)).isEqualTo(COMPLETED);

        var restarted = new TaskStore(database.toString());
        restarted.addFromMeeting(OWNER, importId, actions, COMPLETED_AT);
        restarted.addFromMeeting("other-owner", importId, actions, COMPLETED_AT);
        assertThat(restarted.openTasks(OWNER)).containsExactly(open.getFirst(), open.getLast());
        assertThat(restarted.openTasks("other-owner")).extracting(TaskStore.OpenTask::text).containsExactlyElementsOf(actions);
        assertThat(restarted.completeFromTelegram(OWNER, closedId, 74, COMPLETED_AT.plusSeconds(5)))
                .isEqualTo(ALREADY_COMPLETED);
        assertThat(completion(database, closedId)).isEqualTo(new CompletionStamp(COMPLETED_AT, 73));
    }

    private void createSession13Database(Path database) throws SQLException {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE tasks (
                        id INTEGER PRIMARY KEY,
                        owner_id TEXT NOT NULL,
                        source TEXT NOT NULL,
                        text TEXT NOT NULL,
                        created_at_ms INTEGER NOT NULL,
                        due_at_ms INTEGER,
                        telegram_update_id INTEGER,
                        UNIQUE (owner_id, telegram_update_id)
                    )
                    """);
            try (var insert = connection.prepareStatement("""
                    INSERT INTO tasks VALUES (42, ?, 'telegram', 'Задача из сессии 13', ?, ?, 12)
                    """)) {
                insert.setString(1, OWNER);
                insert.setLong(2, CREATED_AT.toEpochMilli());
                insert.setLong(3, PAST_DUE.toEpochMilli());
                insert.executeUpdate();
            }
        }
    }

    private CompletionStamp completion(Path database, long taskId) throws SQLException {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                var statement = connection.prepareStatement("""
                        SELECT completed_at_ms, completed_telegram_update_id FROM tasks WHERE id = ?
                        """)) {
            statement.setLong(1, taskId);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return new CompletionStamp(Instant.ofEpochMilli(result.getLong("completed_at_ms")),
                        result.getLong("completed_telegram_update_id"));
            }
        }
    }

    private record CompletionStamp(Instant at, long updateId) {}
}
