package ru.zgys.personalassistant.obsidian;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.stream.Collectors;

public final class DqfFiles {
    private final MarkdownVault vault;

    public DqfFiles(String vaultPath, String name) {
        vault = new MarkdownVault(vaultPath, name);
    }

    public static String path(String relativeSlug, long id) {
        String base = Arrays.stream(relativeSlug.split("/")).map(DqfFiles::component).collect(Collectors.joining("/"));
        return base + " (" + id + ").md";
    }

    private static String component(String slug) {
        String name = slug.replaceAll("[\\\\:*?\"<>|#^\\[\\]]", "_").replaceFirst("^\\.", "_");
        // Leave space for the ID and extension even with four-byte Unicode characters.
        return name.substring(0, name.offsetByCodePoints(0, Math.min(54, name.codePointCount(0, name.length()))));
    }

    public static String digest(String markdown) {
        return MarkdownVault.sha256(markdown.getBytes(StandardCharsets.UTF_8));
    }

    public boolean missing(String path) throws IOException {
        return Files.notExists(resolve(path), NOFOLLOW_LINKS);
    }

    public void write(String path, String markdown, String previousDigest) throws IOException {
        var file = resolve(path);
        String current = currentDigest(file);
        if (current != null) {
            if (current.equals(digest(markdown))) {
                return;
            }
            if (!current.equals(previousDigest)) {
                throw new IOException("Файл копии DQF изменён локально или путь уже занят.");
            }
        }
        try (var note = MarkdownVault.stageNote(file.getParent(), markdown)) {
            if (current == null) {
                note.publish(file);
            } else {
                Files.move(note.file(), file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    public void removeAfterMove(String path, String previousDigest) throws IOException {
        var file = resolve(path);
        String current = currentDigest(file);
        if (current != null && current.equals(previousDigest)) {
            Files.delete(file);
        } else if (current != null) {
            throw new IOException("Старая копия DQF изменена локально.");
        }
    }

    private String currentDigest(Path file) throws IOException {
        if (Files.notExists(file, NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            throw new IOException("Путь к копии DQF занят каталогом или ссылкой.");
        }
        return MarkdownVault.sha256(MarkdownVault.readBytes(vault.root(), file));
    }

    private Path resolve(String path) throws IOException {
        var relative = Path.of(path);
        if (relative.isAbsolute() || !relative.normalize().equals(relative) || relative.startsWith("..")
                || !path.endsWith(".md")) {
            throw new IOException("Недопустимый путь копии DQF.");
        }
        Path parent = vault.root();
        for (var part : MarkdownVault.DQF_DIRECTORY.resolve(relative).getParent()) {
            parent = parent.resolve(part);
            if (Files.isDirectory(parent, NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                Files.createDirectory(parent);
            } catch (FileAlreadyExistsException ex) {
                if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) {
                    throw new IOException("Путь к папке DQF занят файлом или ссылкой.");
                }
            }
        }
        return parent.resolve(relative.getFileName());
    }
}
