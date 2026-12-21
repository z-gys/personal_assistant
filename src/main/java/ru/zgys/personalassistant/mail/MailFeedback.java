package ru.zgys.personalassistant.mail;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.sqlite.SQLiteDataSource;
import ru.zgys.personalassistant.storage.SqliteFile;

@Repository
public final class MailFeedback {
    private static final Pattern MESSAGE_LINK = Pattern.compile(
            "(?i:https://mail\\.360\\.yandex\\.ru)/\\?uid=[0-9]+#/message/[0-9]+");
    private final SQLiteDataSource database;

    MailFeedback(@Value("${assistant.sqlite.path:data/personal-assistant.sqlite3}") String path)
            throws IOException, SQLException {
        database = SqliteFile.dataSource(path);
        try (var connection = database.getConnection(); var schema = connection.createStatement()) {
            schema.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS missed_mail (
                        owner_id TEXT NOT NULL,
                        telegram_update_id INTEGER NOT NULL,
                        message_url TEXT NOT NULL,
                        reported_at_ms INTEGER NOT NULL,
                        PRIMARY KEY (owner_id, telegram_update_id)
                    )
                    """);
            schema.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS unimportant_mail (
                        owner_id TEXT NOT NULL,
                        telegram_update_id INTEGER NOT NULL,
                        brief_mail_id INTEGER NOT NULL REFERENCES brief_mail(id),
                        reported_at_ms INTEGER NOT NULL,
                        PRIMARY KEY (owner_id, telegram_update_id)
                    )
                    """);
        }
    }

    boolean markMissed(String ownerId, long updateId, String link, Instant reportedAt) {
        if (!MESSAGE_LINK.matcher(link).matches()) {
            return false;
        }
        try (var connection = database.getConnection(); var insert = connection.prepareStatement("""
                INSERT INTO missed_mail (owner_id, telegram_update_id, message_url, reported_at_ms)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (owner_id, telegram_update_id) DO NOTHING
                """)) {
            insert.setString(1, ownerId);
            insert.setLong(2, updateId);
            insert.setString(3, link);
            insert.setLong(4, reportedAt.toEpochMilli());
            insert.executeUpdate();
            return true;
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось сохранить отметку о пропущенном письме.", ex);
        }
    }

    boolean markUnimportant(String ownerId, long updateId, String id, Instant reportedAt) {
        try (var connection = database.getConnection(); var lookup = connection.prepareStatement("""
                SELECT id FROM brief_mail WHERE owner_id = ? AND shown_id = ?
                """); var insert = connection.prepareStatement("""
                INSERT INTO unimportant_mail (owner_id, telegram_update_id, brief_mail_id, reported_at_ms)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (owner_id, telegram_update_id) DO NOTHING
                """)) {
            connection.setAutoCommit(false);
            lookup.setString(1, ownerId);
            lookup.setString(2, id);
            try (var row = lookup.executeQuery()) {
                if (!row.next()) {
                    return false;
                }
                insert.setLong(3, row.getLong(1));
            }
            insert.setString(1, ownerId);
            insert.setLong(2, updateId);
            insert.setLong(4, reportedAt.toEpochMilli());
            insert.executeUpdate();
            connection.commit();
            return true;
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось сохранить отметку об ошибочно включённом письме.", ex);
        }
    }

    /** Число отметок о пропущенных письмах на указанный момент включительно. */
    public long missedCount(String ownerId, Instant asOf) {
        return count("SELECT COUNT(*) FROM missed_mail WHERE owner_id = ? AND reported_at_ms <= ?", ownerId, asOf);
    }

    /** Число отметок об ошибочно включённых письмах на указанный момент включительно. */
    public long unimportantCount(String ownerId, Instant asOf) {
        return count("SELECT COUNT(*) FROM unimportant_mail WHERE owner_id = ? AND reported_at_ms <= ?", ownerId, asOf);
    }

    private long count(String sql, String ownerId, Instant asOf) {
        try (var connection = database.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setString(1, ownerId);
            query.setLong(2, asOf.toEpochMilli());
            try (var result = query.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось подсчитать отметки о письмах.", ex);
        }
    }
}
