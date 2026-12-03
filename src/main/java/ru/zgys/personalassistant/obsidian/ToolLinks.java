package ru.zgys.personalassistant.obsidian;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.Arrays;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.Link;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.zgys.personalassistant.http.HttpLink;

@Component
public final class ToolLinks {
    private static final String NOTE = "Полезные ссылки.md";
    private static final int MAX_WRITE_ATTEMPTS = 3;
    private static final Pattern MARKDOWN = Pattern.compile("[\\\\`*_{}\\[\\]<>~|]");
    private static final Pattern BARE_LINK = Pattern.compile("(?i)\\bhttps?://[^\\s<>\"`]+",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern TRAILING_PUNCTUATION = Pattern.compile("[.,;!]+$");
    private static final Parser PARSER = Parser.builder().build();

    private final MarkdownVault vault;
    private final NoteReader reader;

    @Autowired
    ToolLinks(@Value("${assistant.obsidian.path:}") String path,
            @Value("${assistant.obsidian.vault-name:}") String name) {
        this(path, name, note -> MarkdownVault.readBytes(note.getParent(), note));
    }

    ToolLinks(String path, String name, NoteReader reader) {
        vault = new MarkdownVault(path, name);
        this.reader = reader;
    }

    public boolean alreadySaved(URI url, long updateId) {
        try {
            String content = decode(reader.read(vault.root().resolve(NOTE)));
            var matches = search(content, url, updateMarker(updateId));
            return matches.urlFound || matches.markerFound;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public synchronized boolean appendIfNew(URI url, long updateId, String description) {
        try {
            Path note = vault.root().resolve(NOTE);
            String marker = updateMarker(updateId);
            for (int attempt = 0; attempt <= MAX_WRITE_ATTEMPTS; attempt++) {
                byte[] version = reader.read(note);
                String existing = decode(version);
                var matches = search(existing, url, marker);
                if (matches.urlFound || matches.markerFound) {
                    return false;
                }
                // После последнего конфликта проверяем дубликат без новой записи.
                if (attempt == MAX_WRITE_ATTEMPTS) {
                    break;
                }
                String updated = withEntry(existing, url, marker, description);
                if (replaceIfCurrent(note, version, updated)) {
                    return true;
                }
            }
            throw new IOException("Заметка Obsidian менялась при каждой попытке записи.");
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static String withEntry(String existing, URI url, String marker, String description) {
        String lineEnding = existing.contains("\r\n") ? "\r\n" : "\n";
        String separator = existing.isEmpty() || existing.endsWith(lineEnding + lineEnding) ? ""
                : existing.endsWith(lineEnding) ? lineEnding : lineEnding + lineEnding;
        String escaped = MARKDOWN.matcher(description)
                .replaceAll(match -> Matcher.quoteReplacement("\\" + match.group()));
        String entry = "- <" + url.toASCIIString() + "> — " + escaped + " " + marker + lineEnding;
        String updated = existing + separator + entry;
        var added = search(updated, url, marker);
        if (!added.urlFound || !added.markerFound) {
            throw new IllegalStateException("Конец заметки находится внутри незакрытого блока Markdown.");
        }
        return updated;
    }

    private static String decode(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static String updateMarker(long updateId) {
        return "<!-- assistant:save_tool:" + updateId + " -->";
    }

    private static LinkSearch search(String content, URI url, String marker) {
        var search = new LinkSearch(url.toASCIIString(), marker);
        PARSER.parse(content).accept(search);
        return search;
    }

    private static String withoutWrappingPunctuation(String candidate) {
        String stripped = TRAILING_PUNCTUATION.matcher(candidate).replaceFirst("");
        long open = stripped.chars().filter(character -> character == '(').count();
        long close = stripped.chars().filter(character -> character == ')').count();
        int end = stripped.length();
        while (close > open && stripped.charAt(end - 1) == ')') {
            end--;
            close--;
        }
        return stripped.substring(0, end);
    }

    private static final class LinkSearch extends AbstractVisitor {
        private final String url;
        private final String marker;
        private boolean urlFound;
        private boolean markerFound;

        LinkSearch(String url, String marker) {
            this.url = url;
            this.marker = marker;
        }

        @Override
        public void visit(Link link) {
            urlFound = urlFound || matches(link.getDestination());
        }

        @Override
        public void visit(HtmlInline html) {
            markerFound = markerFound || marker.equals(html.getLiteral());
        }

        @Override
        public void visit(Text text) {
            if (!urlFound) {
                urlFound = BARE_LINK.matcher(text.getLiteral()).results().anyMatch(match -> {
                    String candidate = match.group();
                    return matches(candidate) || matches(withoutWrappingPunctuation(candidate));
                });
            }
        }

        private boolean matches(String candidate) {
            try {
                return url.equals(HttpLink.normalize(candidate).toASCIIString());
            } catch (IllegalArgumentException ex) {
                return false;
            }
        }
    }

    private boolean replaceIfCurrent(Path note, byte[] version, String content) throws IOException {
        Path directory = note.getParent();
        var permissions = Files.getFileAttributeView(note, PosixFileAttributeView.class, NOFOLLOW_LINKS);
        Path temp = Files.createTempFile(directory, ".assistant-links-", ".tmp");
        try {
            Files.writeString(temp, content);
            if (permissions != null) {
                Files.setAttribute(temp, "posix:permissions", permissions.readAttributes().permissions(), NOFOLLOW_LINKS);
            }
            if (!stillCurrent(note, version)) {
                return false;
            }
            Files.move(temp, note, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private boolean stillCurrent(Path note, byte[] version) throws IOException {
        var before = Files.readAttributes(note, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!Arrays.equals(version, reader.read(note))) {
            return false;
        }
        // Синхронизация может заменить файл, пока открытый поток ещё читает прежнюю версию.
        var after = Files.readAttributes(note, BasicFileAttributes.class, NOFOLLOW_LINKS);
        return after.isRegularFile() && Objects.equals(before.fileKey(), after.fileKey())
                && before.size() == after.size() && before.lastModifiedTime().equals(after.lastModifiedTime());
    }

    @FunctionalInterface
    interface NoteReader {
        byte[] read(Path note) throws IOException;
    }
}
