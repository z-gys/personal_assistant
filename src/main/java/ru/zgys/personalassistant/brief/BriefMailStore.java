package ru.zgys.personalassistant.brief;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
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
                    CREATE TABLE IF NOT EXISTS brief_runs (
                        owner_id TEXT NOT NULL,
                        planned_date TEXT NOT NULL,
                        planned_at_ms INTEGER NOT NULL,
                        PRIMARY KEY (owner_id, planned_date)
                    )
                    """);
            statement.executeUpdate("""
                    CREATE INDEX IF NOT EXISTS brief_runs_by_time ON brief_runs (owner_id, planned_at_ms)
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS brief_mail (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        owner_id TEXT NOT NULL,
                        account TEXT NOT NULL,
                        uid_validity INTEGER NOT NULL,
                        imap_uid INTEGER NOT NULL,
                        message_id TEXT,
                        UNIQUE (owner_id, account, uid_validity, imap_uid)
                    )
                    """);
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

    record IncludedMail(long id, Inbox.Mail mail) {}
}
