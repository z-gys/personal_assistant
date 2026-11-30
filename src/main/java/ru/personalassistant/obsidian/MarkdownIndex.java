package ru.personalassistant.obsidian;

import java.io.IOException;
import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
    private Connection index;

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
        }
        try (var statement = index.prepareStatement("""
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
        Connection previous = index;
        try {
            index = build();
            if (previous != null) {
                previous.close();
            }
        } catch (IOException | SQLException ex) {
            throw new IllegalStateException("Не удалось построить индекс Obsidian.", ex);
        }
    }

    private Connection build() throws IOException, SQLException {
        var root = vault.root();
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
            try (var insert = next.prepareStatement("""
                    INSERT INTO markdown_fragments (note_path, original_url, title, fragment) VALUES (?, ?, ?, ?)
                    """)) {
                for (var file : vault.notes(root)) {
                    insertNote(insert, vault.readNote(root, file));
                }
            }
            next.commit();
            next.setAutoCommit(true);
            return next;
        } catch (IOException | SQLException | RuntimeException ex) {
            try {
                next.close();
            } catch (SQLException closeFailure) {
                ex.addSuppressed(closeFailure);
            }
            throw ex;
        }
    }

    private static void insertNote(PreparedStatement insert, MarkdownVault.Note note) throws SQLException {
        String body = note.body().strip();
        insert.setString(1, note.path());
        insert.setString(2, note.originalUrl());
        for (int start = 0; start < body.length();) {
            int end = fragmentEnd(body, start);
            String fragment = body.substring(start, end).strip();
            if (!fragment.isEmpty()) {
                insert.setString(3, start == 0 ? note.title() : "");
                insert.setString(4, fragment);
                insert.executeUpdate();
            }
            start = end;
        }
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
                index.close();
                index = null;
            } catch (SQLException ex) {
                throw new IllegalStateException("Не удалось закрыть индекс Obsidian.", ex);
            }
        }
    }

    public record Hit(String notePath, URI noteUri, Optional<URI> originalUri, String fragment) {}
}
