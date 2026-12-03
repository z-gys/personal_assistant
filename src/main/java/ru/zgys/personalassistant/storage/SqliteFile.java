package ru.zgys.personalassistant.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

public final class SqliteFile {
    private SqliteFile() {}

    public static SQLiteDataSource dataSource(String configuredPath) throws IOException {
        Path path = Path.of(configuredPath).toAbsolutePath().normalize();
        if (configuredPath.isBlank() || path.getParent() == null) {
            throw new IllegalArgumentException("Укажите путь к файлу SQLite в assistant.sqlite.path.");
        }
        Files.createDirectories(path.getParent());
        SQLiteConfig config = new SQLiteConfig();
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        var dataSource = new SQLiteDataSource(config);
        dataSource.setUrl("jdbc:sqlite:" + path.toUri().toASCIIString());
        return dataSource;
    }
}
