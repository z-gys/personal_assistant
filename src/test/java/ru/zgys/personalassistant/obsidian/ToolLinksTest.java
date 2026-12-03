package ru.zgys.personalassistant.obsidian;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.zgys.personalassistant.http.HttpLink;

class ToolLinksTest {
    private static final URI TOOL = URI.create("https://example.test/tool");
    private static final String DESCRIPTION = "Проверяет резервные копии.";
    private static final String HEADER = "# Полезные ссылки\n\n";
    private static final FileTime MODIFIED_TIME = FileTime.fromMillis(1_700_000_000_000L);

    @TempDir
    Path vault;

    @Test
    void preservesAnExternalEditEvenWhenSizeAndModificationTimeStayTheSame() throws IOException {
        String old = HEADER + "Версия А.\n";
        String external = old.replace("Версия А", "Версия Б");
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), old);
        Files.setLastModifiedTime(note, MODIFIED_TIME);
        long originalSize = Files.size(note);
        var firstRead = new AtomicBoolean(true);
        var links = new ToolLinks(vault.toString(), "", path -> {
            byte[] snapshot = MarkdownVault.readBytes(path.getParent(), path);
            if (firstRead.getAndSet(false)) {
                Files.writeString(note, external);
                Files.setLastModifiedTime(note, MODIFIED_TIME);
                assertThat(Files.size(note)).isEqualTo(originalSize);
                assertThat(Files.getLastModifiedTime(note)).isEqualTo(MODIFIED_TIME);
            }
            return snapshot;
        });

        assertThat(links.appendIfNew(TOOL, 42, DESCRIPTION)).isTrue();
        assertThat(Files.readString(note)).isEqualTo(external + "\n" + entry(TOOL, 42));
        assertOnlyNoteRemains(note);
    }

    @Test
    void preservesAnAtomicReplacementWhenTheVersionReadStillReturnsTheOldFile() throws IOException {
        String old = HEADER + "Версия А.\n";
        String external = HEADER + "Версия Б.\n";
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), old);
        Path externalVersion = Files.writeString(vault.resolve(".sync.tmp"), external);
        Files.setLastModifiedTime(note, MODIFIED_TIME);
        Files.setLastModifiedTime(externalVersion, FileTime.from(MODIFIED_TIME.toInstant().plusSeconds(2)));
        var reads = new AtomicInteger();
        var links = new ToolLinks(vault.toString(), "", path -> {
            byte[] snapshot = MarkdownVault.readBytes(path.getParent(), path);
            if (reads.incrementAndGet() == 2) {
                Files.move(externalVersion, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            return snapshot;
        });

        assertThat(links.appendIfNew(TOOL, 42, DESCRIPTION)).isTrue();
        assertThat(Files.readString(note)).isEqualTo(external + "\n" + entry(TOOL, 42));
        assertOnlyNoteRemains(note);
    }

    @Test
    void recognizesTheSameLinkWhenSyncPublishesItBeforeTheVersionCheck() throws IOException {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), HEADER);
        String external = HEADER + "- [Проверка копий](HTTPS://EXAMPLE.TEST/tool) — Правка синхронизации.\n";
        Path externalVersion = Files.writeString(vault.resolve(".sync.tmp"), external);
        var reads = new AtomicInteger();
        var links = new ToolLinks(vault.toString(), "", path -> {
            if (reads.incrementAndGet() == 2) {
                Files.move(externalVersion, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            return MarkdownVault.readBytes(path.getParent(), path);
        });

        assertThat(links.appendIfNew(TOOL, 42, DESCRIPTION)).isFalse();
        assertThat(Files.readString(note)).isEqualTo(external);
        assertOnlyNoteRemains(note);
    }

    @Test
    void abandonsTheSaveWhenSyncKeepsChangingTheNoteAndSupportsARetry() throws IOException {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), HEADER);
        var reads = new AtomicInteger();
        var links = new ToolLinks(vault.toString(), "", path -> {
            int read = reads.incrementAndGet();
            if (read % 2 == 0) {
                Files.writeString(path, HEADER + "Версия синхронизации " + (read / 2) + ".\n");
            }
            return MarkdownVault.readBytes(path.getParent(), path);
        });

        assertThatThrownBy(() -> links.appendIfNew(TOOL, 42, DESCRIPTION)).isInstanceOf(UncheckedIOException.class);
        String lastExternal = HEADER + "Версия синхронизации 3.\n";
        assertThat(Files.readString(note)).isEqualTo(lastExternal);
        assertOnlyNoteRemains(note);
        assertThat(new ToolLinks(vault.toString(), "").appendIfNew(TOOL, 42, DESCRIPTION)).isTrue();
        assertThat(Files.readString(note)).isEqualTo(lastExternal + "\n" + entry(TOOL, 42));
    }

    @Test
    void reportsADuplicateWhenSyncAddsTheLinkOnTheLastWriteAttempt() throws IOException {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), HEADER);
        String external = HEADER + "- <" + TOOL + "> — Добавлено синхронизацией.\n";
        var reads = new AtomicInteger();
        var links = new ToolLinks(vault.toString(), "", path -> {
            int read = reads.incrementAndGet();
            if (read == 2 || read == 4) {
                Files.writeString(path, HEADER + "Версия синхронизации " + read + ".\n");
            } else if (read == 6) {
                Files.writeString(path, external);
            }
            return MarkdownVault.readBytes(path.getParent(), path);
        });

        assertThat(links.appendIfNew(TOOL, 42, DESCRIPTION)).isFalse();
        assertThat(Files.readString(note)).isEqualTo(external);
        assertOnlyNoteRemains(note);
    }

    @Test
    void preservesBothEntriesWhenTwoDifferentLinksAreSavedConcurrently() throws Exception {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), HEADER);
        var links = new ToolLinks(vault.toString(), "");
        URI otherTool = URI.create("https://example.test/other");

        assertThat(saveConcurrently(links, otherTool)).containsExactly(true, true);
        assertThat(Files.readString(note)).isIn(
                HEADER + entry(TOOL, 42) + "\n" + entry(otherTool, 43),
                HEADER + entry(otherTool, 43) + "\n" + entry(TOOL, 42));
        assertOnlyNoteRemains(note);
    }

    @Test
    void savesOnlyOneEntryWhenEquivalentLinksAreSubmittedConcurrently() throws Exception {
        Path note = Files.writeString(vault.resolve("Полезные ссылки.md"), HEADER);
        var links = new ToolLinks(vault.toString(), "");
        URI sameTool = HttpLink.normalize("HTTPS://EXAMPLE.TEST/tool");

        var outcomes = saveConcurrently(links, sameTool);
        assertThat(outcomes).containsExactlyInAnyOrder(true, false);
        long savedUpdate = outcomes.getFirst() ? 42 : 43;
        assertThat(Files.readString(note)).isEqualTo(HEADER + entry(TOOL, savedUpdate));
        assertOnlyNoteRemains(note);
    }

    private static List<Boolean> saveConcurrently(ToolLinks links, URI secondTool) throws Exception {
        var start = new CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                start.await(5, SECONDS);
                return links.appendIfNew(TOOL, 42, DESCRIPTION);
            });
            var second = workers.submit(() -> {
                start.await(5, SECONDS);
                return links.appendIfNew(secondTool, 43, DESCRIPTION);
            });
            return List.of(first.get(5, SECONDS), second.get(5, SECONDS));
        }
    }

    private void assertOnlyNoteRemains(Path note) throws IOException {
        try (var files = Files.list(vault)) {
            assertThat(files.toList()).containsExactly(note);
        }
    }

    private static String entry(URI url, long updateId) {
        return "- <" + url + "> — " + DESCRIPTION + " <!-- assistant:save_tool:" + updateId + " -->\n";
    }
}
