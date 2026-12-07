package ru.zgys.personalassistant.obsidian;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.zgys.personalassistant.http.HttpLink;

@Component
public final class ArticleNotes {
    private static final Pattern UNSAFE_FILENAME = Pattern.compile("[\\\\/:*?\"<>|#^\\[\\]]+");
    private static final Pattern FILENAME_EDGES = Pattern.compile("^[. ]+|[. ]+$");
    private static final int MAX_FILENAME_CODE_POINTS = 60;
    private static final int MAX_FILENAME_ATTEMPTS = 100;

    private final MarkdownVault vault;
    private final Map<Path, ArticleIdentity> identities = new HashMap<>();

    ArticleNotes(@Value("${assistant.obsidian.path:}") String path,
            @Value("${assistant.obsidian.vault-name:}") String name) {
        vault = new MarkdownVault(path, name);
    }

    public synchronized boolean alreadySaved(String url, long updateId) {
        try {
            return alreadySaved(vault.root(), HttpLink.normalize(url).toString(), updateId, false);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public List<String> sections() {
        try {
            Path root = vault.root();
            return vault.listing(root).directories().stream().map(root::relativize)
                    .filter(ArticleNotes::isArticleSection).map(MarkdownVault::relativePath).sorted().toList();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public synchronized boolean saveIfNew(String url, long updateId, String section, String title, List<String> points,
            Runnable beforeWrite) {
        try {
            Path root = vault.root();
            if (alreadySaved(root, HttpLink.normalize(url).toString(), updateId, true)) {
                return false;
            }
            Path relative = Path.of(section).normalize();
            Path directory = root.resolve(relative);
            if (relative.isAbsolute() || !directory.startsWith(root) || directory.equals(root)
                    || !isArticleSection(relative) || !isExistingDirectory(directory)) {
                throw new SectionUnavailable();
            }
            try {
                writeNote(directory, filename(title), markdown(url, updateId, title, points), beforeWrite);
            } catch (NoSuchFileException ex) {
                if (!isExistingDirectory(directory)) {
                    throw new SectionUnavailable();
                }
                throw ex;
            }
            return true;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static boolean isExistingDirectory(Path directory) throws IOException {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            return directory.equals(directory.toRealPath());
        } catch (IOException ex) {
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
                return false;
            }
            throw ex;
        }
    }

    public static final class SectionUnavailable extends UncheckedIOException {
        private SectionUnavailable() {
            super(new IOException("Раздел Obsidian изменился до сохранения статьи."));
        }
    }

    private boolean alreadySaved(Path root, String normalizedUrl, long updateId, boolean verifyContents) throws IOException {
        var notes = vault.notes(root);
        identities.keySet().retainAll(new HashSet<>(notes));
        for (Path note : notes) {
            var version = MarkdownVault.version(note);
            var identity = identities.get(note);
            if (verifyContents || identity == null || version == null || !version.equals(identity.version())
                    || identity.matches(normalizedUrl, updateId)) {
                identity = readIdentity(root, note, version);
            }
            if (identity.matches(normalizedUrl, updateId)) {
                return true;
            }
        }
        return false;
    }

    private ArticleIdentity readIdentity(Path root, Path note, MarkdownVault.FileVersion version) throws IOException {
        var properties = vault.properties(root, note);
        var identity = new ArticleIdentity(version, properties.get("article_telegram_update_id") instanceof Number id
                ? id.toString() : null, properties.get("article_url") instanceof String url ? url : null);
        identities.put(note, identity);
        return identity;
    }

    private record ArticleIdentity(MarkdownVault.FileVersion version, String updateId, String url) {
        boolean matches(String normalizedUrl, long candidateId) {
            return Long.toString(candidateId).equals(updateId) || (url != null && ArticleNotes.matches(normalizedUrl, url));
        }
    }

    private static boolean matches(String normalizedUrl, String existing) {
        try {
            return normalizedUrl.equals(HttpLink.normalize(existing).toString());
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static boolean isArticleSection(Path relative) {
        return !relative.startsWith(MarkdownVault.DQF_DIRECTORY)
                && !relative.startsWith(MarkdownVault.TRANSCRIPT_DIRECTORY);
    }

    private static String filename(String title) {
        String base = UNSAFE_FILENAME.matcher(title).replaceAll(" ");
        int length = Math.min(MAX_FILENAME_CODE_POINTS, base.codePointCount(0, base.length()));
        base = FILENAME_EDGES.matcher(base.substring(0, base.offsetByCodePoints(0, length))).replaceAll("");
        return base.isEmpty() ? "Статья" : base;
    }

    private static String markdown(String url, long updateId, String title, List<String> points) {
        var note = new StringBuilder("---\narticle_url: '").append(url.replace("'", "''")).append("'\n")
                .append("article_telegram_update_id: ").append(updateId).append("\n---\n\n")
                .append("# ").append(MarkdownVault.escapeInline(title)).append("\n\n");
        for (String point : points) {
            note.append("- ").append(MarkdownVault.escapeInline(point)).append('\n');
        }
        return note.toString();
    }

    private static void writeNote(Path directory, String basename, String markdown, Runnable beforeWrite)
            throws IOException {
        try (var note = MarkdownVault.stageNote(directory, markdown)) {
            if (!isExistingDirectory(directory)) {
                throw new SectionUnavailable();
            }
            beforeWrite.run();
            for (int attempt = 1; attempt <= MAX_FILENAME_ATTEMPTS; attempt++) {
                String suffix = attempt == 1 ? "" : " (" + attempt + ")";
                try {
                    note.publish(directory.resolve(basename + suffix + ".md"));
                    return;
                } catch (FileAlreadyExistsException ex) {
                    // Одноимённая заметка сохраняется, для статьи пробуем следующее имя.
                }
            }
            throw new IOException("Не удалось подобрать свободное имя заметки статьи.");
        }
    }
}
