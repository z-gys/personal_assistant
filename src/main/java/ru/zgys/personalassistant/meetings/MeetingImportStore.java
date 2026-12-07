package ru.zgys.personalassistant.meetings;

import java.io.IOException;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.sqlite.SQLiteDataSource;
import ru.zgys.personalassistant.meetings.MeetingExtraction.Summary;
import ru.zgys.personalassistant.storage.SqliteFile;

@Repository
class MeetingImportStore {
    private final SQLiteDataSource dataSource;
    private final ObjectMapper json;

    MeetingImportStore(@Value("${assistant.sqlite.path:data/personal-assistant.sqlite3}") String path,
            ObjectMapper json) throws IOException, SQLException {
        this.dataSource = SqliteFile.dataSource(path);
        this.json = json;
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS meeting_imports (
                        owner_id TEXT NOT NULL,
                        meeting_key TEXT NOT NULL,
                        import_id TEXT NOT NULL UNIQUE,
                        title TEXT NOT NULL,
                        starts_at_moscow TEXT NOT NULL,
                        extraction TEXT NOT NULL,
                        published INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (owner_id, meeting_key)
                    )
                    """);
        }
    }

    Set<String> importedKeys(String ownerId) {
        try (var connection = dataSource.getConnection(); var query = connection.prepareStatement("""
                SELECT meeting_key FROM meeting_imports WHERE owner_id = ?
                """)) {
            query.setString(1, ownerId);
            try (var result = query.executeQuery()) {
                Set<String> keys = new HashSet<>();
                while (result.next()) {
                    keys.add(result.getString(1));
                }
                return keys;
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось проверить журнал импорта встреч.", ex);
        }
    }

    Optional<PreparedMeeting> prepare(String ownerId, MeetingTranscript transcript, Summary summary) {
        var prepared = new PreparedMeeting(UUID.randomUUID(), transcript.title(), transcript.startsAt(), summary);
        try (var connection = dataSource.getConnection(); var insert = connection.prepareStatement("""
                INSERT INTO meeting_imports (owner_id, meeting_key, import_id, title, starts_at_moscow, extraction)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (owner_id, meeting_key) DO NOTHING
                """)) {
            insert.setString(1, ownerId);
            insert.setString(2, transcript.key());
            insert.setString(3, prepared.id().toString());
            insert.setString(4, prepared.title());
            insert.setString(5, prepared.startsAt().toString());
            insert.setString(6, json.writeValueAsString(summary));
            return insert.executeUpdate() == 1 ? Optional.of(prepared) : Optional.empty();
        } catch (SQLException | JsonProcessingException ex) {
            throw new IllegalStateException("Не удалось сохранить итоги встречи перед публикацией.", ex);
        }
    }

    List<PreparedMeeting> pending(String ownerId) {
        try (var connection = dataSource.getConnection(); var query = connection.prepareStatement("""
                SELECT import_id, title, starts_at_moscow, extraction
                FROM meeting_imports WHERE owner_id = ? AND published = 0 ORDER BY starts_at_moscow, title
                """)) {
            query.setString(1, ownerId);
            try (var result = query.executeQuery()) {
                List<PreparedMeeting> pending = new ArrayList<>();
                while (result.next()) {
                    pending.add(new PreparedMeeting(UUID.fromString(result.getString("import_id")),
                            result.getString("title"), LocalDateTime.parse(result.getString("starts_at_moscow")),
                            json.readValue(result.getString("extraction"), Summary.class)));
                }
                return pending;
            }
        } catch (SQLException | JsonProcessingException ex) {
            throw new IllegalStateException("Не удалось прочитать подготовленные итоги встреч.", ex);
        }
    }

    void markPublished(String ownerId, UUID id) {
        try (var connection = dataSource.getConnection(); var update = connection.prepareStatement("""
                UPDATE meeting_imports SET published = 1 WHERE owner_id = ? AND import_id = ?
                """)) {
            update.setString(1, ownerId);
            update.setString(2, id.toString());
            update.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось записать публикацию итогов встречи.", ex);
        }
    }

    record PreparedMeeting(UUID id, String title, LocalDateTime startsAt, Summary summary) {}
}
