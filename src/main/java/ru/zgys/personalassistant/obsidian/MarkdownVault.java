package ru.zgys.personalassistant.obsidian;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

final class MarkdownVault {
    private static final Logger LOG = LoggerFactory.getLogger(MarkdownVault.class);
    static final Path DQF_DIRECTORY = Path.of("Работа", "DQF", "Яндекс Вики");
    static final Path MEETING_DIRECTORY = Path.of("Работа", "Встречи");
    static final Path TRANSCRIPT_DIRECTORY = MEETING_DIRECTORY.resolve("raw");
    private static final String PROPERTY_OPEN = "---[ \\t]*";
    private static final String PROPERTY_CLOSE = "(?:---|\\.\\.\\.)[ \\t]*";
    private static final Pattern HEADER_OPEN = Pattern.compile("\\uFEFF?" + PROPERTY_OPEN);
    private static final Pattern HEADER_CLOSE = Pattern.compile(PROPERTY_CLOSE);
    private static final Pattern FRONT_MATTER =
            Pattern.compile("(?ms)\\A" + PROPERTY_OPEN + "\\n(.*?)^" + PROPERTY_CLOSE + "(?:\\n|\\z)");
    private static final Pattern MARKDOWN = Pattern.compile("[\\\\`*_{}\\[\\]<>~|]");

    private final Path configuredPath;
    private final String vaultName;
    private final Yaml yaml;

    MarkdownVault(String vaultPath, String vaultName) {
        configuredPath = vaultPath.isBlank() ? null : Path.of(vaultPath).toAbsolutePath().normalize();
        this.vaultName = vaultName.isBlank() && configuredPath != null && configuredPath.getFileName() != null
                ? configuredPath.getFileName().toString() : vaultName;
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        yaml = new Yaml(new SafeConstructor(options));
    }

    Path root() throws IOException {
        if (configuredPath == null) {
            throw new IllegalStateException("Укажите путь к хранилищу в assistant.obsidian.path.");
        }
        if (vaultName.isBlank()) {
            throw new IllegalStateException("Укажите имя хранилища в assistant.obsidian.vault-name.");
        }
        Path root = configuredPath.toRealPath();
        if (!Files.isDirectory(root)) {
            throw new IOException("Путь к хранилищу Obsidian должен указывать на каталог.");
        }
        return root;
    }

    List<Path> notes(Path root) throws IOException {
        return listing(root).notes();
    }

    Listing listing(Path root) throws IOException {
        List<Path> notes = new ArrayList<>();
        List<Path> directories = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) {
                if (!directory.equals(root)) {
                    if (directory.getFileName().toString().startsWith(".")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    directories.add(directory);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String name = file.getFileName().toString();
                if (attrs.isRegularFile() && !name.startsWith(".") && name.toLowerCase(Locale.ROOT).endsWith(".md")) {
                    notes.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return new Listing(notes, directories);
    }

    static String relativePath(Path relative) {
        return relative.toString().replace(File.separatorChar, '/');
    }

    record FileVersion(Object inode, Object device, FileTime changed, FileTime modified, long size) {}

    static FileVersion version(Path file) throws IOException {
        if (!file.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            return null;
        }
        var attributes = Files.readAttributes(file, "unix:dev,ino,ctime,lastModifiedTime,size", LinkOption.NOFOLLOW_LINKS);
        return new FileVersion(attributes.get("ino"), attributes.get("dev"), (FileTime) attributes.get("ctime"),
                (FileTime) attributes.get("lastModifiedTime"), (Long) attributes.get("size"));
    }

    Note parseNote(Path relative, byte[] bytes) throws IOException {
        String filename = relative.getFileName().toString();
        String title = filename.substring(0, filename.length() - ".md".length());
        String content = markdownText(bytes);

        var frontMatter = FRONT_MATTER.matcher(content);
        if (frontMatter.find()) {
            Map<?, ?> properties = readProperties(frontMatter.group(1));
            if (properties != null) {
                String source = relative.startsWith(DQF_DIRECTORY) ? originalUrl(properties) : null;
                return new Note(title, source, content.substring(frontMatter.end()));
            }
        }
        return new Note(title, null, content);
    }

    Map<?, ?> properties(Path root, Path file) throws IOException {
        try (var reader = new BufferedReader(new InputStreamReader(openMarkdown(root, file), StandardCharsets.UTF_8))) {
            String first = reader.readLine();
            if (first == null || !HEADER_OPEN.matcher(first).matches()) {
                return Map.of();
            }
            var frontMatter = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (HEADER_CLOSE.matcher(line).matches()) {
                    Map<?, ?> properties = readProperties(frontMatter.toString());
                    return properties == null ? Map.of() : properties;
                }
                frontMatter.append(line).append('\n');
            }
            return Map.of();
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Недоступен обязательный алгоритм SHA-256.", ex);
        }
    }

    static String markdownText(byte[] bytes) throws IOException {
        String content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                .replace("\r\n", "\n").replace('\r', '\n');
        return content.startsWith("\uFEFF") ? content.substring(1) : content;
    }

    static String escapeInline(String text) {
        return MARKDOWN.matcher(text).replaceAll(match -> Matcher.quoteReplacement("\\" + match.group()));
    }

    static StagedNote stageNote(Path directory, String markdown) throws IOException {
        // Обычное создание файла применяет права и ACL каталога как для других заметок.
        var note = new StagedNote(Files.createFile(directory.resolve(".assistant-note-" + UUID.randomUUID() + ".tmp")));
        try {
            Files.writeString(note.file(), markdown, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            return note;
        } catch (IOException | RuntimeException ex) {
            note.close();
            throw ex;
        }
    }

    record StagedNote(Path file) implements AutoCloseable {
        void publish(Path target) throws IOException {
            // Жёсткая ссылка публикует полностью записанный файл одним действием.
            Files.createLink(target, file);
        }

        @Override
        public void close() {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ex) {
                LOG.warn("Не удалось удалить временный файл заметки ({}).", ex.getClass().getSimpleName());
            }
        }
    }

    static byte[] readBytes(Path root, Path file) throws IOException {
        try (var input = openMarkdown(root, file)) {
            return input.readAllBytes();
        }
    }

    static InputStream openMarkdown(Path root, Path file) throws IOException {
        Path parent = file.getParent();
        if (!file.startsWith(root) || !parent.equals(parent.toRealPath())) {
            throw new IOException("Путь к заметке изменился при чтении хранилища Obsidian.");
        }
        return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
    }

    private Map<?, ?> readProperties(String frontMatter) {
        if (frontMatter.isBlank()) {
            return Map.of();
        }
        try {
            return yaml.load(frontMatter) instanceof Map<?, ?> properties ? properties : null;
        } catch (YAMLException ex) {
            return null;
        }
    }

    private static String originalUrl(Map<?, ?> properties) {
        try {
            if (properties.get("source_url") instanceof String value) {
                URI url = URI.create(value);
                if (url.getHost() != null && url.getUserInfo() == null
                        && ("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))) {
                    return value;
                }
            }
        } catch (IllegalArgumentException ex) {
            // Фрагмент можно процитировать по ссылке на локальную копию.
        }
        return null;
    }

    URI noteUri(String path) {
        return URI.create("obsidian://open?vault=" + encode(vaultName) + "&file=" + encode(path));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    record Note(String title, String originalUrl, String body) {}

    record Listing(List<Path> notes, List<Path> directories) {}
}
