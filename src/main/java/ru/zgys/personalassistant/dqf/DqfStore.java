package ru.zgys.personalassistant.dqf;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.sqlite.SQLiteDataSource;
import ru.zgys.personalassistant.storage.SqliteFile;

final class DqfStore {
    private final SQLiteDataSource database;

    DqfStore(String path) throws IOException, SQLException {
        database = SqliteFile.dataSource(path);
        try (var connection = database.getConnection(); var schema = connection.createStatement()) {
            schema.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS dqf_schedule (
                        owner_id TEXT PRIMARY KEY NOT NULL, last_attempt_date TEXT NOT NULL
                    )
                    """);
            schema.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS dqf_pages (
                        owner_id TEXT NOT NULL, page_id INTEGER NOT NULL, revision INTEGER NOT NULL,
                        path TEXT NOT NULL, source_url TEXT NOT NULL, digest TEXT NOT NULL,
                        PRIMARY KEY (owner_id, page_id), UNIQUE (owner_id, path)
                    )
                    """);
            schema.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS dqf_pending (
                        owner_id TEXT NOT NULL, page_id INTEGER NOT NULL, revision INTEGER NOT NULL,
                        path TEXT NOT NULL, source_url TEXT NOT NULL, digest TEXT NOT NULL, markdown TEXT NOT NULL,
                        PRIMARY KEY (owner_id, page_id), UNIQUE (owner_id, path)
                    )
                    """);
        }
    }

    record State(long id, long revision, String path, String url, String digest) {}

    record Note(State state, String markdown) {}

    boolean claim(String owner, LocalDate date) throws SQLException {
        try (var connection = database.getConnection(); var claim = connection.prepareStatement("""
                INSERT INTO dqf_schedule (owner_id, last_attempt_date) VALUES (?, ?)
                ON CONFLICT (owner_id) DO UPDATE SET last_attempt_date = excluded.last_attempt_date
                WHERE last_attempt_date < excluded.last_attempt_date
                """)) {
            claim.setString(1, owner);
            claim.setString(2, date.toString());
            return claim.executeUpdate() == 1;
        }
    }

    private static State state(ResultSet row) throws SQLException {
        return new State(row.getLong("page_id"), row.getLong("revision"), row.getString("path"),
                row.getString("source_url"), row.getString("digest"));
    }

    Map<Long, State> published(String owner) throws SQLException {
        try (var connection = database.getConnection(); var query = connection.prepareStatement("""
                SELECT page_id, revision, path, source_url, digest FROM dqf_pages WHERE owner_id = ?
                """)) {
            query.setString(1, owner);
            var states = new LinkedHashMap<Long, State>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    var state = state(rows);
                    states.put(state.id(), state);
                }
            }
            return states;
        }
    }

    List<Note> pending(String owner) throws SQLException {
        try (var connection = database.getConnection(); var query = connection.prepareStatement("""
                SELECT page_id, revision, path, source_url, digest, markdown
                FROM dqf_pending WHERE owner_id = ? ORDER BY page_id
                """)) {
            query.setString(1, owner);
            var notes = new ArrayList<Note>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    notes.add(new Note(state(rows), rows.getString("markdown")));
                }
            }
            return notes;
        }
    }

    void stage(String owner, List<Note> notes) throws SQLException {
        try (var connection = database.getConnection(); var insert = connection.prepareStatement("""
                INSERT INTO dqf_pending (owner_id, page_id, revision, path, source_url, digest, markdown)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            connection.setAutoCommit(false);
            for (var note : notes) {
                var state = note.state();
                insert.setString(1, owner);
                insert.setLong(2, state.id());
                insert.setLong(3, state.revision());
                insert.setString(4, state.path());
                insert.setString(5, state.url());
                insert.setString(6, state.digest());
                insert.setString(7, note.markdown());
                insert.addBatch();
            }
            insert.executeBatch();
            connection.commit();
        }
    }

    // A completed listing only establishes visibility. Even repeated omissions cannot authorize removal.
    void finish(String owner) throws SQLException {
        try (var connection = database.getConnection(); var publish = connection.prepareStatement("""
                INSERT INTO dqf_pages (owner_id, page_id, revision, path, source_url, digest)
                SELECT owner_id, page_id, revision, path, source_url, digest FROM dqf_pending WHERE owner_id = ?
                ON CONFLICT (owner_id, page_id) DO UPDATE SET revision = excluded.revision,
                    path = excluded.path, source_url = excluded.source_url, digest = excluded.digest
                """); var clear = connection.prepareStatement("DELETE FROM dqf_pending WHERE owner_id = ?")) {
            connection.setAutoCommit(false);
            publish.setString(1, owner);
            publish.executeUpdate();
            clear.setString(1, owner);
            clear.executeUpdate();
            connection.commit();
        }
    }
}
