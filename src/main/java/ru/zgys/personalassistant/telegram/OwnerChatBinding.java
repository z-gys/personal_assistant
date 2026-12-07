package ru.zgys.personalassistant.telegram;

import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.sqlite.SQLiteDataSource;
import ru.zgys.personalassistant.storage.SqliteFile;

@Component
public final class OwnerChatBinding {
    private final SQLiteDataSource database;
    private final TelegramOwner owner;
    private volatile boolean verified;

    OwnerChatBinding(@Value("${assistant.sqlite.path:data/personal-assistant.sqlite3}") String path, TelegramOwner owner)
            throws IOException, SQLException {
        this.database = SqliteFile.dataSource(path);
        this.owner = owner;
        try (var connection = database.getConnection(); var schema = connection.createStatement()) {
            schema.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS verified_telegram_chats (
                        owner_id TEXT NOT NULL, user_id INTEGER NOT NULL, chat_id INTEGER NOT NULL,
                        PRIMARY KEY (owner_id, user_id, chat_id))
                    """);
            try (var select = connection.prepareStatement("""
                    SELECT 1 FROM verified_telegram_chats WHERE owner_id = ? AND user_id = ? AND chat_id = ?
                    """)) {
                bind(select);
                try (var rows = select.executeQuery()) {
                    verified = rows.next();
                }
            }
        }
    }

    public boolean verified() {
        return verified;
    }

    synchronized void confirm() {
        if (verified) {
            return;
        }
        try (var connection = database.getConnection(); var insert = connection.prepareStatement("""
                INSERT INTO verified_telegram_chats (owner_id, user_id, chat_id) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING
                """)) {
            bind(insert);
            insert.executeUpdate();
            verified = true;
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось подтвердить привязку личного чата.", ex);
        }
    }

    private void bind(PreparedStatement statement) throws SQLException {
        statement.setString(1, owner.id());
        statement.setLong(2, owner.userId());
        statement.setLong(3, owner.chatId());
    }
}
