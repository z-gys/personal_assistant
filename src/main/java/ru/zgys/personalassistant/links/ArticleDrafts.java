package ru.zgys.personalassistant.links;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.sqlite.SQLiteDataSource;
import ru.zgys.personalassistant.storage.SqliteFile;

@Repository
class ArticleDrafts {
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};

    private final SQLiteDataSource dataSource;
    private final ObjectMapper json;

    ArticleDrafts(@Value("${assistant.sqlite.path:data/personal-assistant.sqlite3}") String configuredPath,
            ObjectMapper json) throws IOException, SQLException {
        this.dataSource = SqliteFile.dataSource(configuredPath);
        this.json = json;
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS article_drafts (
                        owner_id TEXT NOT NULL,
                        telegram_update_id INTEGER NOT NULL,
                        url TEXT NOT NULL,
                        shown_sections TEXT NOT NULL,
                        title TEXT NOT NULL,
                        key_points TEXT NOT NULL,
                        completed_telegram_update_id INTEGER,
                        PRIMARY KEY (owner_id, telegram_update_id)
                    )
                    """);
        }
    }

    Optional<Draft> find(String ownerId, long commandUpdateId) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                SELECT url, shown_sections, title, key_points, completed_telegram_update_id
                FROM article_drafts WHERE owner_id = ? AND telegram_update_id = ?
                """)) {
            statement.setString(1, ownerId);
            statement.setLong(2, commandUpdateId);
            try (var result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Draft(commandUpdateId, result.getString("url"),
                        json.readValue(result.getString("shown_sections"), STRINGS), result.getString("title"),
                        json.readValue(result.getString("key_points"), STRINGS),
                        result.getObject("completed_telegram_update_id") != null));
            }
        } catch (SQLException | JsonProcessingException ex) {
            throw new IllegalStateException("Не удалось прочитать черновик статьи из SQLite.", ex);
        }
    }

    Draft add(String ownerId, long commandUpdateId, String url, String section, String title, List<String> points) {
        List<String> initialSections = List.of(section);
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                INSERT INTO article_drafts (owner_id, telegram_update_id, url, shown_sections, title, key_points)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (owner_id, telegram_update_id) DO NOTHING
                """)) {
            statement.setString(1, ownerId);
            statement.setLong(2, commandUpdateId);
            statement.setString(3, url);
            statement.setString(4, json.writeValueAsString(initialSections));
            statement.setString(5, title);
            statement.setString(6, json.writeValueAsString(points));
            if (statement.executeUpdate() == 1) {
                return new Draft(commandUpdateId, url, initialSections, title, points, false);
            }
        } catch (SQLException | JsonProcessingException ex) {
            throw new IllegalStateException("Не удалось сохранить черновик статьи в SQLite.", ex);
        }
        return find(ownerId, commandUpdateId).orElseThrow();
    }

    void rememberSections(String ownerId, long commandUpdateId, List<String> sections) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                UPDATE article_drafts SET shown_sections = ?
                WHERE owner_id = ? AND telegram_update_id = ? AND completed_telegram_update_id IS NULL
                """)) {
            statement.setString(1, json.writeValueAsString(sections));
            statement.setString(2, ownerId);
            statement.setLong(3, commandUpdateId);
            statement.executeUpdate();
        } catch (SQLException | JsonProcessingException ex) {
            throw new IllegalStateException("Не удалось запомнить предложенные разделы в SQLite.", ex);
        }
    }

    void complete(String ownerId, long commandUpdateId, long callbackUpdateId) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
                UPDATE article_drafts SET completed_telegram_update_id = ?
                WHERE owner_id = ? AND telegram_update_id = ? AND completed_telegram_update_id IS NULL
                """)) {
            statement.setLong(1, callbackUpdateId);
            statement.setString(2, ownerId);
            statement.setLong(3, commandUpdateId);
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось завершить черновик статьи в SQLite.", ex);
        }
    }

    record Draft(long commandUpdateId, String url, List<String> shownSections, String title, List<String> points,
            boolean completed) {
        Draft {
            shownSections = List.copyOf(shownSections);
            points = List.copyOf(points);
        }
    }
}
