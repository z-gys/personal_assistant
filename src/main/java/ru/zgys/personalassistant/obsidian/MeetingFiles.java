package ru.zgys.personalassistant.obsidian;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static ru.zgys.personalassistant.obsidian.MarkdownVault.MEETING_DIRECTORY;
import static ru.zgys.personalassistant.obsidian.MarkdownVault.TRANSCRIPT_DIRECTORY;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class MeetingFiles {
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH-mm", Locale.ROOT);
    private static final DateTimeFormatter NOTE_TIME = DateTimeFormatter.ofPattern("dd.MM.uuuu 'в' HH:mm", Locale.ROOT);
    private static final String IMPORT_ID = "meeting_import_id";

    private final MarkdownVault vault;
    private final boolean configured;
    private final int maxBytes;

    MeetingFiles(@Value("${assistant.obsidian.path:}") String path,
            @Value("${assistant.obsidian.vault-name:}") String name,
            @Value("${assistant.meetings.max-transcript-bytes:8388608}") int maxBytes) {
        vault = new MarkdownVault(path, name);
        configured = !path.isBlank();
        if (maxBytes < 1 || maxBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Задайте положительный предел размера транскрипта.");
        }
        this.maxBytes = maxBytes;
    }

    public List<String> transcriptNames() throws IOException {
        if (!configured) {
            return List.of();
        }
        Path raw = vault.root().resolve(TRANSCRIPT_DIRECTORY);
        try {
            checkDirectory(raw);
            try (var files = Files.list(raw)) {
                return files.filter(file -> Files.isRegularFile(file, NOFOLLOW_LINKS))
                        .map(file -> file.getFileName().toString()).sorted().toList();
            }
        } catch (NoSuchFileException ex) {
            return List.of();
        }
    }

    private Path transcriptPath(String filename) throws IOException {
        Path root = vault.root();
        Path raw = root.resolve(TRANSCRIPT_DIRECTORY);
        Path file = raw.resolve(filename);
        if (!raw.equals(file.getParent())) {
            throw new IllegalArgumentException("Ожидается имя файла из папки raw.");
        }
        checkDirectory(raw);
        return file;
    }

    public Stamp stamp(String filename) throws IOException {
        Path file = transcriptPath(filename);
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
        var version = MarkdownVault.version(file);
        return new Stamp(attributes.fileKey(), attributes.size(), attributes.lastModifiedTime(),
                version == null ? null : version.changed());
    }

    public record Stamp(Object fileKey, long size, FileTime modified, FileTime changed) {}

    public static final class TooLarge extends IOException {}

    public Optional<Reading> readTranscript(String filename) throws IOException {
        try {
            Path file = transcriptPath(filename);
            var before = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!before.isRegularFile()) {
                return Optional.empty();
            }
            if (before.size() > maxBytes) {
                throw new TooLarge();
            }
            byte[] bytes;
            try (var input = MarkdownVault.openMarkdown(vault.root(), file)) {
                bytes = input.readNBytes((int) before.size() + 1);
            }
            var after = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
            String digest = sha256(bytes);
            Version version = Version.of(before, digest);
            if (!after.isRegularFile() || before.size() != bytes.length || !version.equals(Version.of(after, digest))) {
                return Optional.empty();
            }
            String text = MarkdownVault.markdownText(bytes);
            return text.isBlank() ? Optional.empty() : Optional.of(new Reading(text, version));
        } catch (NoSuchFileException ex) {
            return Optional.empty();
        }
    }

    public boolean containsPublishedNote(UUID importId) throws IOException {
        Path root = vault.root();
        Path raw = root.resolve(TRANSCRIPT_DIRECTORY);
        for (Path note : vault.notes(root)) {
            if (!note.startsWith(raw) && isPublished(root, note, importId)) {
                return true;
            }
        }
        return false;
    }

    public void publish(UUID importId, Note note) throws IOException {
        Path root = vault.root();
        Path directory = root.resolve(MEETING_DIRECTORY);
        checkDirectory(directory);
        String date = FILE_TIME.format(note.startsAt());
        Path preferred = directory.resolve(date + " " + note.title() + ".md");
        Path alternative = directory.resolve(date + " Итоги " + importId + ".md");
        if (!directory.equals(preferred.getParent())) {
            throw new IllegalArgumentException("Название встречи должно помещаться в имени заметки.");
        }
        if (isPublished(root, preferred, importId) || isPublished(root, alternative, importId)) {
            return;
        }
        try (var staged = MarkdownVault.stageNote(directory, markdown(importId, note))) {
            checkDirectory(directory);
            if (!publishAt(root, preferred, importId, staged) && !publishAt(root, alternative, importId, staged)) {
                throw new FileAlreadyExistsException(alternative.getFileName().toString());
            }
        }
    }

    private boolean publishAt(Path root, Path target, UUID id, MarkdownVault.StagedNote staged) throws IOException {
        try {
            staged.publish(target);
            return true;
        } catch (FileAlreadyExistsException ex) {
            return isPublished(root, target, id);
        }
    }

    private boolean isPublished(Path root, Path path, UUID id) throws IOException {
        try {
            return Files.isRegularFile(path, NOFOLLOW_LINKS)
                    && id.toString().equals(vault.properties(root, path).get(IMPORT_ID));
        } catch (NoSuchFileException ex) {
            return false;
        }
    }

    private static void checkDirectory(Path directory) throws IOException {
        if (!directory.equals(directory.toRealPath()) || !Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            throw new IOException("Недоступен каталог для импорта встреч.");
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Недоступен обязательный алгоритм SHA-256.", ex);
        }
    }

    private static String markdown(UUID importId, Note note) {
        var markdown = new StringBuilder("---\n").append(IMPORT_ID).append(": ").append(importId)
                .append("\n---\n\n# ").append(MarkdownVault.escapeInline(note.title())).append("\n\n")
                .append(NOTE_TIME.format(note.startsAt())).append(" МСК\n\n");
        appendSection(markdown, "Темы", note.topics(), "Темы не выделены.");
        markdown.append('\n');
        appendSection(markdown, "Договорённости", note.agreements(), "Договорённости не зафиксированы.");
        return markdown.toString();
    }

    private static void appendSection(StringBuilder markdown, String heading, List<String> items, String empty) {
        markdown.append("## ").append(heading).append("\n\n");
        if (items.isEmpty()) {
            markdown.append(empty).append('\n');
        }
        for (String item : items) {
            markdown.append("- ").append(MarkdownVault.escapeInline(item)).append('\n');
        }
    }

    public record Note(String title, LocalDateTime startsAt, List<String> topics, List<String> agreements) {
        public Note {
            topics = List.copyOf(topics);
            agreements = List.copyOf(agreements);
        }
    }

    public record Reading(String text, Version version) {}

    public record Version(Object fileKey, long size, FileTime modified, FileTime created, String digest) {
        private static Version of(BasicFileAttributes attributes, String digest) {
            return new Version(attributes.fileKey(), attributes.size(), attributes.lastModifiedTime(),
                    attributes.creationTime(), digest);
        }
    }
}
