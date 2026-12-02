package ru.personalassistant.obsidian;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.HtmlInline;
import org.commonmark.node.Link;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.personalassistant.http.HttpLink;

@Component
public final class ToolLinks {
    private static final String NOTE = "Полезные ссылки.md";
    private static final Pattern MARKDOWN = Pattern.compile("[\\\\`*_{}\\[\\]<>~|]");
    private static final Pattern BARE_LINK = Pattern.compile("(?i)\\bhttps?://[^\\s<>\"`]+",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern TRAILING_PUNCTUATION = Pattern.compile("[.,;!]+$");
    private static final Parser PARSER = Parser.builder().build();

    private final MarkdownVault vault;

    ToolLinks(@Value("${assistant.obsidian.path:}") String path,
            @Value("${assistant.obsidian.vault-name:}") String name) {
        vault = new MarkdownVault(path, name);
    }

    public boolean alreadySaved(URI url, long updateId) {
        try {
            var matches = search(read(vault.root().resolve(NOTE)), url, updateMarker(updateId));
            return matches.urlFound || matches.markerFound;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public synchronized boolean appendIfNew(URI url, long updateId, String description) {
        try {
            Path note = vault.root().resolve(NOTE);
            String existing = read(note);
            String marker = updateMarker(updateId);
            var matches = search(existing, url, marker);
            if (matches.urlFound || matches.markerFound) {
                return false;
            }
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
            replace(note, updated);
            return true;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static String read(Path note) throws IOException {
        byte[] bytes = MarkdownVault.readBytes(note.getParent(), note);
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

    private static void replace(Path note, String content) throws IOException {
        Path directory = note.getParent();
        var permissions = Files.getFileAttributeView(note, PosixFileAttributeView.class, NOFOLLOW_LINKS);
        Path temp = Files.createTempFile(directory, ".assistant-links-", ".tmp");
        try {
            Files.writeString(temp, content);
            if (permissions != null) {
                Files.setAttribute(temp, "posix:permissions", permissions.readAttributes().permissions(), NOFOLLOW_LINKS);
            }
            Files.move(temp, note, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
