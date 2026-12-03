package ru.zgys.personalassistant.tasks;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

@Repository
class TaskStore {
    private final SQLiteDataSource dataSource;

    TaskStore(@Value("${assistant.sqlite.path:data/personal-assistant.sqlite3}") String configuredPath)
            throws IOException, SQLException {
        Path path = Path.of(configuredPath).toAbsolutePath().normalize();
        if (configuredPath.isBlank() || path.getParent() == null) {
            throw new IllegalArgumentException("Укажите путь к файлу SQLite в assistant.sqlite.path.");
        }
        Files.createDirectories(path.getParent());
        SQLiteConfig config = new SQLiteConfig();
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        dataSource = new SQLiteDataSource(config);
        dataSource.setUrl("jdbc:sqlite:" + path.toUri().toASCIIString());
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS tasks (
                        id INTEGER PRIMARY KEY,
                        owner_id TEXT NOT NULL,
                        source TEXT NOT NULL,
                        text TEXT NOT NULL,
                        created_at_ms INTEGER NOT NULL,
                        due_at_ms INTEGER,
                        telegram_update_id INTEGER,
                        completed_at_ms INTEGER,
                        completed_telegram_update_id INTEGER,
                        first_reminded_at_ms INTEGER,
                        UNIQUE (owner_id, telegram_update_id)
                    )
                    """);
            boolean hasCompletionColumns;
            try (var result = statement.executeQuery("""
                    SELECT name FROM pragma_table_info('tasks') WHERE name = 'completed_at_ms'
                    """)) {
                hasCompletionColumns = result.next();
            }
            if (!hasCompletionColumns) {
                statement.executeUpdate("ALTER TABLE tasks ADD COLUMN completed_at_ms INTEGER");
                statement.executeUpdate("ALTER TABLE tasks ADD COLUMN completed_telegram_update_id INTEGER");
            }
            boolean hasReminderColumn;
            try (var result = statement.executeQuery("""
                    SELECT name FROM pragma_table_info('tasks') WHERE name = 'first_reminded_at_ms'
                    """)) {
                hasReminderColumn = result.next();
            }
            if (!hasReminderColumn) {
                statement.executeUpdate("ALTER TABLE tasks ADD COLUMN first_reminded_at_ms INTEGER");
            }
            statement.executeUpdate("""
                    CREATE INDEX IF NOT EXISTS tasks_due_for_reminder ON tasks (owner_id, due_at_ms, id)
                    WHERE due_at_ms IS NOT NULL AND completed_at_ms IS NULL AND first_reminded_at_ms IS NULL
                    """);
            connection.commit();
        }
    }

    long addFromTelegram(String ownerId, long updateId, String text, Instant createdAt, Instant dueAt) {
        // Одна транзакция SQLite сохраняет и задачу, и ключ доставленного обновления.
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                INSERT INTO tasks (owner_id, source, text, created_at_ms, due_at_ms, telegram_update_id)
                VALUES (?, 'telegram', ?, ?, ?, ?)
                ON CONFLICT (owner_id, telegram_update_id) DO NOTHING
                """)) {
            statement.setString(1, ownerId);
            statement.setString(2, text);
            statement.setLong(3, createdAt.toEpochMilli());
            statement.setObject(4, dueAt == null ? null : dueAt.toEpochMilli());
            statement.setLong(5, updateId);
            statement.executeUpdate();
            try (var lookup = connection.prepareStatement("""
                    SELECT id FROM tasks WHERE owner_id = ? AND telegram_update_id = ?
                    """)) {
                lookup.setString(1, ownerId);
                lookup.setLong(2, updateId);
                try (var result = lookup.executeQuery()) {
                    if (result.next()) {
                        return result.getLong("id");
                    }
                    throw new SQLException("Сохранённая задача не найдена.");
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось сохранить задачу в SQLite.", ex);
        }
    }

    Completion completeFromTelegram(String ownerId, long taskId, long updateId, Instant completedAt) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                UPDATE tasks SET completed_at_ms = ?, completed_telegram_update_id = ?
                WHERE owner_id = ? AND id = ? AND completed_at_ms IS NULL
                """)) {
            statement.setLong(1, completedAt.toEpochMilli());
            statement.setLong(2, updateId);
            statement.setString(3, ownerId);
            statement.setLong(4, taskId);
            if (statement.executeUpdate() == 1) {
                return Completion.COMPLETED;
            }
            try (var lookup = connection.prepareStatement("""
                    SELECT 1 FROM tasks WHERE owner_id = ? AND id = ? AND completed_at_ms IS NOT NULL
                    """)) {
                lookup.setString(1, ownerId);
                lookup.setLong(2, taskId);
                try (var result = lookup.executeQuery()) {
                    return result.next() ? Completion.ALREADY_COMPLETED : Completion.UNAVAILABLE;
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось завершить задачу в SQLite.", ex);
        }
    }

    List<OpenTask> openTasks(String ownerId) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                SELECT id, text, due_at_ms FROM tasks WHERE owner_id = ? AND completed_at_ms IS NULL
                ORDER BY created_at_ms, id
                """)) {
            statement.setString(1, ownerId);
            try (var result = statement.executeQuery()) {
                List<OpenTask> tasks = new ArrayList<>();
                while (result.next()) {
                    tasks.add(new OpenTask(result.getLong("id"), result.getString("text"),
                            readInstant(result, "due_at_ms")));
                }
                return List.copyOf(tasks);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось получить открытые задачи из SQLite.", ex);
        }
    }

    List<Reminder> dueReminders(String ownerId, Instant now) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                SELECT id, text FROM tasks
                WHERE owner_id = ? AND due_at_ms <= ? AND completed_at_ms IS NULL AND first_reminded_at_ms IS NULL
                ORDER BY due_at_ms, id
                """)) {
            statement.setString(1, ownerId);
            statement.setLong(2, now.toEpochMilli());
            try (var result = statement.executeQuery()) {
                List<Reminder> reminders = new ArrayList<>();
                while (result.next()) {
                    reminders.add(new Reminder(result.getLong("id"), result.getString("text")));
                }
                return reminders;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось получить задачи для напоминаний из SQLite.", ex);
        }
    }

    boolean isAwaitingReminder(String ownerId, long taskId) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                SELECT 1 FROM tasks
                WHERE owner_id = ? AND id = ? AND completed_at_ms IS NULL AND first_reminded_at_ms IS NULL
                """)) {
            statement.setString(1, ownerId);
            statement.setLong(2, taskId);
            try (var result = statement.executeQuery()) {
                return result.next();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось проверить статус задачи в SQLite.", ex);
        }
    }

    void markReminderSent(String ownerId, long taskId, Instant sentAt) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                UPDATE tasks SET first_reminded_at_ms = ?
                WHERE owner_id = ? AND id = ? AND first_reminded_at_ms IS NULL
                """)) {
            statement.setLong(1, sentAt.toEpochMilli());
            statement.setString(2, ownerId);
            statement.setLong(3, taskId);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось сохранить отметку о напоминании в SQLite.", ex);
        }
    }

    List<TaskTiming> executionTimings(String ownerId, Instant asOf) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                SELECT id, due_at_ms, first_reminded_at_ms, completed_at_ms FROM tasks
                WHERE owner_id = ? AND created_at_ms <= ? AND (due_at_ms <= ? OR first_reminded_at_ms <= ?)
                ORDER BY id
                """)) {
            long cutoff = asOf.toEpochMilli();
            statement.setString(1, ownerId);
            statement.setLong(2, cutoff);
            statement.setLong(3, cutoff);
            statement.setLong(4, cutoff);
            try (var result = statement.executeQuery()) {
                List<TaskTiming> timings = new ArrayList<>();
                while (result.next()) {
                    timings.add(new TaskTiming(result.getLong("id"), readInstant(result, "due_at_ms"),
                            readInstant(result, "first_reminded_at_ms"), readInstant(result, "completed_at_ms")));
                }
                return timings;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось получить данные для расчёта метрик задач из SQLite.", ex);
        }
    }

    private static Instant readInstant(ResultSet result, String column) throws SQLException {
        long millis = result.getLong(column);
        return result.wasNull() ? null : Instant.ofEpochMilli(millis);
    }

    enum Completion { COMPLETED, ALREADY_COMPLETED, UNAVAILABLE }

    record OpenTask(long id, String text, Instant dueAt) {}

    record Reminder(long taskId, String text) {}

    record TaskTiming(long taskId, Instant dueAt, Instant firstRemindedAt, Instant completedAt) {}
}
