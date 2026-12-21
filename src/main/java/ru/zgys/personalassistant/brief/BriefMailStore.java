package ru.zgys.personalassistant.brief;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import org.sqlite.SQLiteDataSource;
import ru.zgys.personalassistant.mail.Inbox;
import ru.zgys.personalassistant.storage.SqliteFile;

@Repository
final class BriefMailStore {
    private final SQLiteDataSource database;

    BriefMailStore(@Value("${assistant.sqlite.path:data/personal-assistant.sqlite3}") String path)
            throws IOException, SQLException {
        database = SqliteFile.dataSource(path);
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS brief_mail (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        owner_id TEXT NOT NULL,
                        account TEXT NOT NULL,
                        uid_validity INTEGER NOT NULL,
                        imap_uid INTEGER NOT NULL,
                        message_id TEXT,
                        shown_id TEXT,
                        UNIQUE (owner_id, account, uid_validity, imap_uid)
                    )
                    """);
            boolean hasShownId;
            try (var columns = statement.executeQuery(
                    "SELECT 1 FROM pragma_table_info('brief_mail') WHERE name = 'shown_id'")) {
                hasShownId = columns.next();
            }
            if (!hasShownId) {
                // До появления подтверждений ID назначался ещё до попытки отправить бриф.
                statement.executeUpdate("ALTER TABLE brief_mail ADD COLUMN shown_id TEXT");
            }
            statement.executeUpdate("""
                    CREATE UNIQUE INDEX IF NOT EXISTS brief_mail_shown ON brief_mail (owner_id, shown_id)
                    """);
            connection.commit();
        }
    }

    List<IncludedMail> remember(String owner, Inbox.Selection inbox, List<Inbox.Mail> chosen) {
        List<IncludedMail> included = new ArrayList<>();
        try (var connection = database.getConnection(); var insert = connection.prepareStatement("""
                INSERT INTO brief_mail (owner_id, account, uid_validity, imap_uid, message_id)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (owner_id, account, uid_validity, imap_uid)
                DO UPDATE SET message_id = excluded.message_id
                RETURNING id
                """)) {
            connection.setAutoCommit(false);
            insert.setString(1, owner);
            insert.setString(2, inbox.account());
            insert.setLong(3, inbox.uidValidity());
            for (var message : chosen) {
                insert.setLong(4, message.uid());
                insert.setString(5, message.messageId());
                try (var result = insert.executeQuery()) {
                    if (!result.next()) {
                        throw new SQLException("Отсутствует ID письма для брифа.");
                    }
                    included.add(new IncludedMail(result.getLong(1), message));
                }
            }
            connection.commit();
            return included;
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось сохранить ID важных писем.", ex);
        }
    }

    void markShown(String owner, List<Long> ids) {
        try (var connection = database.getConnection(); var update = connection.prepareStatement("""
                UPDATE brief_mail SET shown_id = ? WHERE owner_id = ? AND id = ? AND shown_id IS NULL
                """)) {
            connection.setAutoCommit(false);
            update.setString(2, owner);
            for (long id : ids) {
                update.setString(1, displayId(id));
                update.setLong(3, id);
                update.addBatch();
            }
            update.executeBatch();
            connection.commit();
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось подтвердить показ писем из брифа.", ex);
        }
    }

    static String displayId(long id) {
        return "m-" + id;
    }

    record IncludedMail(long id, Inbox.Mail mail) {}
}
