package ru.zgys.personalassistant.obsidian;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.zgys.personalassistant.http.HttpLink;

@Component
public final class ArticleNotes {
    private static final Logger LOG = LoggerFactory.getLogger(ArticleNotes.class);
    private static final Path TRANSCRIPTS = Path.of("Работа", "Встречи", "raw");
    private static final Pattern UNSAFE_FILENAME = Pattern.compile("[\\\\/:*?\"<>|#^\\[\\]]+");
    private static final Pattern FILENAME_EDGES = Pattern.compile("^[. ]+|[. ]+$");
    private static final int MAX_FILENAME_CODE_POINTS = 60;
    private static final int MAX_FILENAME_ATTEMPTS = 100;

    private final MarkdownVault vault;

    ArticleNotes(@Value("${assistant.obsidian.path:}") String path,
            @Value("${assistant.obsidian.vault-name:}") String name) {
        vault = new MarkdownVault(path, name);
    }

    public synchronized boolean alreadySaved(String url, long updateId) {
        try {
            return alreadySaved(vault.root(), HttpLink.normalize(url).toString(), updateId);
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
            if (alreadySaved(root, HttpLink.normalize(url).toString(), updateId)) {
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

    private boolean alreadySaved(Path root, String normalizedUrl, long updateId) throws IOException {
        for (Path note : vault.notes(root)) {
            var properties = vault.properties(root, note);
            if (properties.get("article_telegram_update_id") instanceof Number id
                    && Long.toString(updateId).equals(id.toString())) {
                return true;
            }
            if (properties.get("article_url") instanceof String url && matches(normalizedUrl, url)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(String normalizedUrl, String existing) {
        try {
            return normalizedUrl.equals(HttpLink.normalize(existing).toString());
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static boolean isArticleSection(Path relative) {
        return !relative.startsWith(MarkdownVault.DQF_DIRECTORY) && !relative.startsWith(TRANSCRIPTS);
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
        // Обычное создание файла применяет права и ACL каталога как для других заметок.
        Path temp = Files.createFile(directory.resolve(".assistant-article-" + UUID.randomUUID() + ".tmp"));
        try {
            Files.writeString(temp, markdown, WRITE, NOFOLLOW_LINKS);
            if (!isExistingDirectory(directory)) {
                throw new SectionUnavailable();
            }
            beforeWrite.run();
            for (int attempt = 1; attempt <= MAX_FILENAME_ATTEMPTS; attempt++) {
                String suffix = attempt == 1 ? "" : " (" + attempt + ")";
                try {
                    // Ссылка публикует полностью записанный файл одним действием и не заменяет чужую заметку.
                    Files.createLink(directory.resolve(basename + suffix + ".md"), temp);
                    return;
                } catch (FileAlreadyExistsException ex) {
                    // Одноимённая заметка сохраняется, для статьи пробуем следующее имя.
                }
            }
            throw new IOException("Не удалось подобрать свободное имя заметки статьи.");
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ex) {
                LOG.warn("Не удалось удалить временный файл статьи ({}).", ex.getClass().getSimpleName());
            }
        }
    }
}
