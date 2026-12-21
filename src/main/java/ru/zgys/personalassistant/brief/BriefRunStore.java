package ru.zgys.personalassistant.brief;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.sqlite.SQLiteDataSource;
import ru.zgys.personalassistant.storage.SqliteFile;

@Repository
final class BriefRunStore {
    private static final Logger LOG = LoggerFactory.getLogger(BriefRunStore.class);
    private final Map<String, Optional<Instant>> deferred = new ConcurrentHashMap<>();
    private final SQLiteDataSource database;
    private final ObjectMapper mapper;

    BriefRunStore(@Value("${assistant.sqlite.path:data/personal-assistant.sqlite3}") String path, ObjectMapper mapper)
            throws IOException, SQLException {
        this.mapper = mapper;
        database = SqliteFile.dataSource(path);
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS brief_runs (
                        owner_id TEXT NOT NULL,
                        planned_date TEXT NOT NULL,
                        planned_at_ms INTEGER NOT NULL,
                        window_start_ms INTEGER,
                        prepared_json TEXT,
                        sent_at_ms INTEGER,
                        PRIMARY KEY (owner_id, planned_date)
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS brief_schedule (
                        owner_id TEXT PRIMARY KEY, first_date TEXT NOT NULL, next_date TEXT NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE INDEX IF NOT EXISTS brief_runs_by_time ON brief_runs (owner_id, planned_at_ms)
                    """);
            var columns = new HashSet<String>();
            try (var rows = statement.executeQuery("PRAGMA table_info(brief_runs)")) {
                while (rows.next()) {
                    columns.add(rows.getString("name"));
                }
            }
            if (!columns.contains("window_start_ms")) {
                statement.executeUpdate("ALTER TABLE brief_runs ADD COLUMN window_start_ms INTEGER");
            }
            if (!columns.contains("prepared_json")) {
                statement.executeUpdate("ALTER TABLE brief_runs ADD COLUMN prepared_json TEXT");
            }
            if (!columns.contains("sent_at_ms")) {
                statement.executeUpdate("ALTER TABLE brief_runs ADD COLUMN sent_at_ms INTEGER");
            }
            if (!columns.contains("attempt")) {
                statement.executeUpdate("ALTER TABLE brief_runs ADD COLUMN attempt TEXT");
            }
            statement.executeUpdate("""
                    CREATE UNIQUE INDEX IF NOT EXISTS active_brief_attempt ON brief_runs (attempt)
                    WHERE attempt IS NOT NULL
                    """);
            // V1 has one application process. No delivery callbacks survive its restart.
            statement.executeUpdate("UPDATE brief_runs SET attempt = NULL WHERE attempt IS NOT NULL");
            connection.commit();
        }
    }

    Instant manualWindowStart(String owner, Instant requestedAt) {
        try (var connection = database.getConnection(); var lookup = connection.prepareStatement("""
                SELECT planned_at_ms FROM brief_runs
                WHERE owner_id = ? AND planned_at_ms <= ?
                ORDER BY planned_at_ms DESC LIMIT 1
                """)) {
            lookup.setString(1, owner);
            lookup.setLong(2, requestedAt.toEpochMilli());
            try (var result = lookup.executeQuery()) {
                return result.next() ? Instant.ofEpochMilli(result.getLong(1)) : requestedAt.minus(Duration.ofHours(24));
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось прочитать плановую границу брифа.", ex);
        }
    }

    List<LocalDate> pending(String owner, Instant now) {
        var today = BriefRequest.morning(owner, LocalDate.ofInstant(now, Brief.MOSCOW));
        var lastDue = now.isBefore(today.at()) ? today.date().minusDays(1) : today.date();
        var first = now.isAfter(today.at()) ? today.date().plusDays(1) : today.date();
        try (var connection = database.getConnection(); var pending = connection.prepareStatement("""
                SELECT planned_date FROM brief_runs
                WHERE owner_id = ? AND sent_at_ms IS NULL AND window_start_ms IS NOT NULL AND planned_date <= ?
                ORDER BY planned_date
                """)) {
            // Retry the acknowledgement itself while this process still knows the delivery outcome.
            for (var entry : deferred.entrySet()) {
                finish(connection, entry.getKey(), entry.getValue());
                deferred.remove(entry.getKey());
            }
            connection.setAutoCommit(false);
            var next = nextDate(connection, owner, first);
            if (!next.isAfter(lastDue)) {
                registerThrough(connection, owner, next, lastDue);
            }
            pending.setString(1, owner);
            pending.setString(2, lastDue.toString());
            var dates = new ArrayList<LocalDate>();
            try (var rows = pending.executeQuery()) {
                while (rows.next()) {
                    dates.add(LocalDate.parse(rows.getString(1)));
                }
            }
            connection.commit();
            return dates;
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось восстановить расписание брифов.", ex);
        }
    }

    private static LocalDate nextDate(Connection connection, String owner, LocalDate first) throws SQLException {
        // On upgrade, the first real morning run is evidence of an already active schedule.
        try (var activate = connection.prepareStatement("""
                INSERT INTO brief_schedule (owner_id, first_date, next_date)
                SELECT ?, COALESCE(MIN(planned_date), ?), COALESCE(MIN(planned_date), ?)
                FROM brief_runs WHERE owner_id = ? AND window_start_ms IS NOT NULL
                ON CONFLICT DO NOTHING
                """); var read = connection.prepareStatement("SELECT next_date FROM brief_schedule WHERE owner_id = ?")) {
            activate.setString(1, owner);
            activate.setString(2, first.toString());
            activate.setString(3, first.toString());
            activate.setString(4, owner);
            activate.executeUpdate();
            read.setString(1, owner);
            try (var row = read.executeQuery()) {
                row.next();
                return LocalDate.parse(row.getString(1));
            }
        }
    }

    private static void registerThrough(Connection connection, String owner, LocalDate next, LocalDate last)
            throws SQLException {
        try (var add = connection.prepareStatement("""
                INSERT INTO brief_runs (owner_id, planned_date, planned_at_ms, window_start_ms)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """); var advance = connection.prepareStatement("UPDATE brief_schedule SET next_date = ? WHERE owner_id = ?")) {
            for (var date = next; !date.isAfter(last); date = date.plusDays(1)) {
                var request = BriefRequest.morning(owner, date);
                add.setString(1, owner);
                add.setString(2, date.toString());
                add.setLong(3, request.at().toEpochMilli());
                add.setLong(4, request.plannedStart().orElseThrow().toEpochMilli());
                add.addBatch();
            }
            add.executeBatch();
            advance.setString(1, last.plusDays(1).toString());
            advance.setString(2, owner);
            advance.executeUpdate();
        }
    }

    record Attempt(String id, BriefRequest request, Optional<PreparedBrief> prepared) {}

    Optional<Attempt> claim(BriefRequest request) {
        String id = UUID.randomUUID().toString();
        try (var connection = database.getConnection(); var claim = connection.prepareStatement("""
                INSERT INTO brief_runs (owner_id, planned_date, planned_at_ms, window_start_ms, attempt)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (owner_id, planned_date) DO UPDATE SET attempt = excluded.attempt
                WHERE sent_at_ms IS NULL AND attempt IS NULL AND window_start_ms IS NOT NULL
                RETURNING planned_at_ms, window_start_ms, prepared_json
                """)) {
            connection.setAutoCommit(false);
            claim.setString(1, request.owner());
            claim.setString(2, request.date().toString());
            claim.setLong(3, request.at().toEpochMilli());
            claim.setLong(4, request.plannedStart().orElseThrow().toEpochMilli());
            claim.setString(5, id);
            Attempt attempt;
            try (var row = claim.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                var stored = new BriefRequest(request.owner(), Instant.ofEpochMilli(row.getLong(1)),
                        Optional.of(Instant.ofEpochMilli(row.getLong(2))));
                String json = row.getString(3);
                attempt = new Attempt(id, stored, json == null ? Optional.empty()
                        : Optional.of(mapper.readValue(json, PreparedBrief.class)));
            }
            connection.commit();
            return Optional.of(attempt);
        } catch (SQLException | JsonProcessingException ex) {
            throw new IllegalStateException("Не удалось зарегистрировать утренний бриф.", ex);
        }
    }

    void prepare(Attempt attempt, PreparedBrief result) {
        try (var connection = database.getConnection(); var update = connection.prepareStatement("""
                UPDATE brief_runs SET prepared_json = ?
                WHERE attempt = ? AND prepared_json IS NULL AND sent_at_ms IS NULL
                """)) {
            update.setString(1, mapper.writeValueAsString(result));
            update.setString(2, attempt.id());
            if (update.executeUpdate() != 1) {
                throw new IllegalStateException("Нет утреннего запуска, ожидающего подготовки.");
            }
        } catch (SQLException | JsonProcessingException ex) {
            throw new IllegalStateException("Не удалось сохранить подготовленный бриф.", ex);
        }
    }

    boolean finish(Attempt attempt, Optional<Instant> confirmedAt) {
        try (var connection = database.getConnection()) {
            finish(connection, attempt.id(), confirmedAt);
            return confirmedAt.isPresent();
        } catch (SQLException ex) {
            deferred.put(attempt.id(), confirmedAt);
            LOG.warn("Запись результата отправки брифа отложена до следующей проверки расписания.");
            return false;
        }
    }

    private static void finish(Connection connection, String id, Optional<Instant> confirmedAt) throws SQLException {
        try (var update = connection.prepareStatement("""
                UPDATE brief_runs SET attempt = NULL, sent_at_ms = ?
                WHERE attempt = ? AND sent_at_ms IS NULL
                """)) {
            update.setObject(1, confirmedAt.map(Instant::toEpochMilli).orElse(null));
            update.setString(2, id);
            update.executeUpdate();
        }
    }
}
