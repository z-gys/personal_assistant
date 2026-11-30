package ru.personalassistant.obsidian;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

final class MarkdownVault {
    private static final Path DQF_DIRECTORY = Path.of("Работа", "DQF", "Яндекс Вики");
    private static final Pattern FRONT_MATTER =
            Pattern.compile("(?ms)\\A---[ \\t]*\\n(.*?)^(?:---|\\.\\.\\.)[ \\t]*(?:\\n|\\z)");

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
        List<Path> notes = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) {
                return !directory.equals(root) && directory.getFileName().toString().startsWith(".")
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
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
        return notes;
    }

    Note readNote(Path root, Path file) throws IOException {
        Path relative = root.relativize(file);
        String path = relative.toString().replace(File.separatorChar, '/');
        String filename = file.getFileName().toString();
        String title = filename.substring(0, filename.length() - ".md".length());
        String content = readText(root, file).replace("\r\n", "\n").replace('\r', '\n');
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }

        var frontMatter = FRONT_MATTER.matcher(content);
        if (frontMatter.find()) {
            Map<?, ?> properties = readProperties(frontMatter.group(1));
            if (properties != null) {
                String source = relative.startsWith(DQF_DIRECTORY) ? originalUrl(properties) : null;
                return new Note(path, title, source, content.substring(frontMatter.end()));
            }
        }
        return new Note(path, title, null, content);
    }

    private static String readText(Path root, Path file) throws IOException {
        Path parent = file.getParent();
        if (!file.startsWith(root) || !parent.equals(parent.toRealPath())) {
            throw new IOException("Путь к заметке изменился при чтении хранилища Obsidian.");
        }
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input.readAllBytes())).toString();
        }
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

    record Note(String path, String title, String originalUrl, String body) {}
}
