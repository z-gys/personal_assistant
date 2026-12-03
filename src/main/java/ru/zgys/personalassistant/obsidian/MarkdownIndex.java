package ru.zgys.personalassistant.obsidian;

import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class MarkdownIndex implements AutoCloseable {
    private static final int MAX_FRAGMENT_LENGTH = 1200;
    private static final Pattern TERM = Pattern.compile("[\\p{L}\\p{N}]+");

    private final MarkdownVault vault;
    private IndexedVault index;

    MarkdownIndex(@Value("${assistant.obsidian.path:}") String vaultPath,
            @Value("${assistant.obsidian.vault-name:}") String vaultName) {
        vault = new MarkdownVault(vaultPath, vaultName);
    }

    public synchronized List<Hit> search(String question, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("Укажите положительное число фрагментов.");
        }
        String query = matchQuery(question);
        if (query.isEmpty()) {
            return List.of();
        }
        if (index == null) {
            rebuild();
        } else {
            refresh();
        }
        try (var statement = index.database().prepareStatement("""
                SELECT note_path, original_url, fragment FROM markdown_fragments
                WHERE markdown_fragments MATCH ?
                ORDER BY rank, note_path, rowid
                LIMIT ?
                """)) {
            statement.setString(1, query);
            statement.setInt(2, limit);
            try (var result = statement.executeQuery()) {
                List<Hit> hits = new ArrayList<>();
                while (result.next()) {
                    String path = result.getString("note_path");
                    var original = Optional.ofNullable(result.getString("original_url")).map(URI::create);
                    hits.add(new Hit(path, vault.noteUri(path), original, result.getString("fragment")));
                }
                return List.copyOf(hits);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось найти фрагменты в индексе Obsidian.", ex);
        }
    }

    public synchronized void rebuild() {
        IndexedVault previous = index;
        try {
            index = build();
            if (previous != null) {
                previous.database().close();
            }
        } catch (IOException | SQLException ex) {
            throw new IllegalStateException("Не удалось построить индекс Obsidian.", ex);
        }
    }

    private IndexedVault build() throws IOException, SQLException {
        Connection next = DriverManager.getConnection("jdbc:sqlite::memory:");
        try {
            try (var statement = next.createStatement()) {
                statement.execute("PRAGMA temp_store = MEMORY");
                next.setAutoCommit(false);
                statement.executeUpdate("""
                        CREATE VIRTUAL TABLE markdown_fragments USING fts5(
                            note_path UNINDEXED, original_url UNINDEXED, title, fragment,
                            tokenize = 'unicode61 remove_diacritics 2'
                        )
                        """);
            }
            return applyChanges(new IndexedVault(next, Map.of(), 0));
        } catch (IOException | SQLException | RuntimeException ex) {
            closeAfterFailure(next, ex);
            throw ex;
        }
    }

    private void refresh() {
        Connection database = index.database();
        try {
            index = applyChanges(index);
        } catch (IOException | SQLException | RuntimeException ex) {
            try {
                database.rollback();
            } catch (SQLException rollbackFailure) {
                ex.addSuppressed(rollbackFailure);
                index = null;
                closeAfterFailure(database, ex);
            }
            throw new IllegalStateException("Не удалось обновить индекс Obsidian.", ex);
        }
    }

    private IndexedVault applyChanges(IndexedVault previous) throws IOException, SQLException {
        Connection database = previous.database();
        var root = vault.root();
        var digest = sha256();
        var hex = HexFormat.of();
        Map<String, IndexedNote> current = new HashMap<>();
        long lastRowId = previous.lastRowId();
        try (var insert = database.prepareStatement("""
                INSERT INTO markdown_fragments (rowid, note_path, original_url, title, fragment) VALUES (?, ?, ?, ?, ?)
                """); var delete = database.prepareStatement("DELETE FROM markdown_fragments WHERE rowid BETWEEN ? AND ?")) {
            for (var file : vault.notes(root)) {
                var relative = root.relativize(file);
                String path = MarkdownVault.relativePath(relative);
                byte[] contents = MarkdownVault.readBytes(root, file);
                String hash = hex.formatHex(digest.digest(contents));
                IndexedNote existing = previous.notes().get(path);
                if (existing != null) {
                    if (hash.equals(existing.hash())) {
                        current.put(path, existing);
                        continue;
                    }
                    deleteNote(delete, existing);
                }
                // Фрагменты одной версии заметки занимают непрерывный диапазон новых rowid.
                long firstRowId = lastRowId + 1;
                lastRowId = insertNote(insert, path, vault.parseNote(relative, contents), lastRowId);
                current.put(path, new IndexedNote(hash, firstRowId, lastRowId));
            }
            for (var entry : previous.notes().entrySet()) {
                if (!current.containsKey(entry.getKey())) {
                    deleteNote(delete, entry.getValue());
                }
            }
        }
        var updated = new IndexedVault(database, Map.copyOf(current), lastRowId);
        database.commit();
        return updated;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 недоступен в JDK.", ex);
        }
    }

    private static void deleteNote(PreparedStatement delete, IndexedNote note) throws SQLException {
        delete.setLong(1, note.firstRowId());
        delete.setLong(2, note.lastRowId());
        delete.executeUpdate();
    }

    private static long insertNote(PreparedStatement insert, String path, MarkdownVault.Note note, long lastRowId)
            throws SQLException {
        String body = note.body().strip();
        insert.setString(2, path);
        insert.setString(3, note.originalUrl());
        for (int start = 0; start < body.length();) {
            int end = fragmentEnd(body, start);
            String fragment = body.substring(start, end).strip();
            if (!fragment.isEmpty()) {
                insert.setLong(1, ++lastRowId);
                insert.setString(4, start == 0 ? note.title() : "");
                insert.setString(5, fragment);
                insert.executeUpdate();
            }
            start = end;
        }
        return lastRowId;
    }

    private static int fragmentEnd(String body, int start) {
        int end = start + Math.min(MAX_FRAGMENT_LENGTH, body.length() - start);
        if (end == body.length()) {
            return end;
        }
        int whitespace = -1;
        for (int boundary = end; boundary >= start + MAX_FRAGMENT_LENGTH / 2; boundary--) {
            char previous = body.charAt(boundary - 1);
            if (previous == '\n' && body.charAt(boundary - 2) == '\n') {
                return boundary;
            }
            if (whitespace < 0 && Character.isWhitespace(previous)) {
                whitespace = boundary;
            }
        }
        if (whitespace >= 0) {
            return whitespace;
        }
        return Character.isLowSurrogate(body.charAt(end)) ? end - 1 : end;
    }

    private static String matchQuery(String question) {
        var matcher = TERM.matcher(question);
        var quotedTerms = new LinkedHashSet<String>();
        while (matcher.find()) {
            quotedTerms.add("\"" + matcher.group().toLowerCase(Locale.ROOT) + "\"");
        }
        return String.join(" OR ", quotedTerms);
    }

    @Override
    @PreDestroy
    public synchronized void close() {
        if (index != null) {
            try {
                index.database().close();
                index = null;
            } catch (SQLException ex) {
                throw new IllegalStateException("Не удалось закрыть индекс Obsidian.", ex);
            }
        }
    }

    private static void closeAfterFailure(Connection database, Exception failure) {
        try {
            database.close();
        } catch (SQLException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    private record IndexedVault(Connection database, Map<String, IndexedNote> notes, long lastRowId) {}

    private record IndexedNote(String hash, long firstRowId, long lastRowId) {}

    public record Hit(String notePath, URI noteUri, Optional<URI> originalUri, String fragment) {}
}
