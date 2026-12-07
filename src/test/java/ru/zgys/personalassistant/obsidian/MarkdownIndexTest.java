package ru.zgys.personalassistant.obsidian;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class MarkdownIndexTest {
    @TempDir
    Path directory;

    @Test
    void findsAMarkdownFragmentAndAnEncodedLinkToTheNote() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault-mount"));
        write(vault, "Guides/A + B.md", "# Памятка\n\nРотация ключей запланирована на среду.\n");
        write(vault, "Guides/Other.md", "Встреча состоится в четверг.\n");

        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new SystemEnvironmentPropertySource("vaultEnv", Map.of(
                    "ASSISTANT_OBSIDIAN_PATH", vault.toString(), "ASSISTANT_OBSIDIAN_VAULT_NAME", "Test Vault")));
            context.register(MarkdownIndex.class);
            context.refresh();
            var index = context.getBean(MarkdownIndex.class);
            assertThat(index.search("РОТАЦИЯ ключей?", 5)).singleElement().satisfies(hit -> {
                assertThat(hit.fragment()).contains("Ротация ключей запланирована на среду.");
                assertThat(hit.noteUri()).hasToString("obsidian://open?vault=Test%20Vault&file=Guides%2FA%20%2B%20B.md");
            });
        }
    }

    @Test
    void readsTheDqfOriginalFromYamlAndRestoresTheSameResultsFromFiles() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault-mount"));
        URI original = URI.create("https://wiki.example.org/dqf/release?team=one&revision=2#steps");
        write(vault, "Работа/DQF/Яндекс Вики/Выпуск.md", "\uFEFF" + """
                ---
                source_url: 'https://wiki.example.org/dqf/release?team=one&revision=2#steps'
                tag: служебноесвойство
                ---
                # Выпуск

                Артефакт подписывает выпускающий инженер.
                """.replace("\n", "\r\n"));
        write(vault, "Работа/DQF/Личная заметка.md", """
                ---
                source_url: https://example.org/ordinary
                ---
                Артефакт лежит в каталоге сборки.
                """);

        List<MarkdownIndex.Hit> hits;
        try (var index = new MarkdownIndex(vault.toString(), "My Vault")) {
            hits = index.search("артефакт", 10);
            assertThat(hits).hasSize(2);
            assertThat(hits).filteredOn(hit -> hit.notePath().endsWith("Выпуск.md")).singleElement().satisfies(hit -> {
                assertThat(hit.originalUri()).contains(original);
                assertThat(hit.fragment()).contains("подписывает выпускающий инженер").doesNotContain("source_url");
                assertThat(hit.noteUri().getQuery()).isEqualTo("vault=My Vault&file=Работа/DQF/Яндекс Вики/Выпуск.md");
            });
            assertThat(hits).filteredOn(hit -> hit.notePath().endsWith("Личная заметка.md")).singleElement()
                    .satisfies(hit -> assertThat(hit.originalUri()).isEmpty());
            assertThat(index.search("служебноесвойство", 10)).isEmpty();
            index.rebuild();
            assertThat(index.search("артефакт", 10)).containsExactlyElementsOf(hits);
        }
        try (var restored = new MarkdownIndex(vault.toString(), "My Vault")) {
            assertThat(restored.search("артефакт", 10)).containsExactlyElementsOf(hits);
        }
    }

    @Test
    void returnsTheRelevantPartOfALongNote() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));
        write(vault, "Справочник.md", "Предисловие.\n\n" + "Подробность ".repeat(400)
                + "\n\nДля проверки используется спектрометр.");

        try (var index = new MarkdownIndex(vault.toString(), "")) {
            assertThat(index.search("спектрометр", 10)).singleElement().satisfies(hit ->
                    assertThat(hit.fragment()).contains("Для проверки используется спектрометр.")
                            .doesNotContain("Предисловие").hasSizeLessThanOrEqualTo(1200));
            assertThat(index.search("Справочник", 10)).singleElement().satisfies(hit ->
                    assertThat(hit.fragment()).contains("Предисловие"));
        }
    }

    @Test
    void warmSearchReadsNoUnchangedMarkdownContent() throws Exception {
        Path vault = Files.createDirectory(directory.resolve("vault")).toRealPath();
        String body = "example ".repeat(1024);
        for (int i = 0; i < 128; i++) {
            Files.writeString(vault.resolve(i + ".md"), body);
        }
        try (var index = new MarkdownIndex(vault.toString(), ""); var recording = new Recording()) {
            assertThat(index.search("example", 6)).hasSize(6);
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO);
            recording.start();
            assertThat(index.search("example", 6)).hasSize(6);
            recording.stop();
            Path file = directory.resolve("readings.jfr");
            recording.dump(file);
            long bytes = RecordingFile.readAllEvents(file).stream()
                    .filter(event -> event.getEventType().getName().equals("jdk.FileRead"))
                    .filter(event -> {
                        String path = event.getString("path");
                        return path != null && path.startsWith(vault + "/") && path.endsWith(".md");
                    }).mapToLong(event -> event.getLong("bytesRead")).sum();
            assertThat(bytes).isZero();
        }
    }

    @Test
    void findsANoteAddedByExternalSyncAfterTheFirstSearch() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));

        try (var index = new MarkdownIndex(vault.toString(), "")) {
            assertThat(index.search("маяк", 5)).isEmpty();

            Path staging = Files.writeString(directory.resolve("download.tmp"), "Маяк виден с берега.");
            Path folder = Files.createDirectory(vault.resolve("Планы"));
            Files.move(staging, folder.resolve("Берег.md"));

            assertThat(index.search("маяк", 5)).singleElement().satisfies(hit -> {
                assertThat(hit.fragment()).contains("Маяк виден с берега.");
                assertThat(hit.noteUri().getQuery()).isEqualTo("vault=vault&file=Планы/Берег.md");
            });
        }
    }

    @Test
    void replacesEditedAndMovedFragmentsAndDropsDeletedNotes() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));
        Path note = write(vault, "Папка/Образец.md", "Минерал берилл хранится в каталоге.");
        write(vault, "Другой образец.md", "Образец турмалина хранится отдельно.");
        write(vault, "Пустая.md", "");
        var modified = Files.getLastModifiedTime(note);
        long originalSize = Files.size(note);

        try (var index = new MarkdownIndex(vault.toString(), "")) {
            assertThat(index.search("берилл", 5)).hasSize(1);

            Files.writeString(note, "Минерал гранат хранится в каталоге.");
            Files.setLastModifiedTime(note, modified);
            assertThat(Files.getLastModifiedTime(note)).isEqualTo(modified);
            assertThat(Files.size(note)).isEqualTo(originalSize);

            assertThat(index.search("берилл", 5)).isEmpty();
            assertThat(index.search("гранат", 5)).singleElement().satisfies(hit ->
                    assertThat(hit.noteUri().getQuery()).endsWith("file=Папка/Образец.md"));

            Path archive = Files.createDirectory(vault.resolve("Архив"));
            Path moved = Files.move(note, archive.resolve("Метка.md"));
            assertThat(index.search("гранат", 5)).singleElement().satisfies(hit ->
                    assertThat(hit.noteUri().getQuery()).endsWith("file=Архив/Метка.md"));
            assertThat(index.search("образец", 5)).singleElement().satisfies(hit ->
                    assertThat(hit.notePath()).isEqualTo("Другой образец.md"));

            Files.delete(moved);
            Files.delete(archive);
            Files.delete(vault.resolve("Пустая.md"));
            assertThat(index.search("гранат метка", 5)).isEmpty();
            assertThat(index.search("турмалина", 5)).hasSize(1);
        }
    }

    @Test
    void updatesTheOriginalUrlWhenSyncReplacesADqfCopyWithUnchangedBody() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));
        String content = """
                ---
                source_url: https://wiki.example.org/dqf/%s
                ---
                Этап подтверждает дежурный инженер.
                """;
        Path note = write(vault, "Работа/DQF/Яндекс Вики/Инструкция.md", content.formatted("old"));

        try (var index = new MarkdownIndex(vault.toString(), "")) {
            var previous = index.search("дежурный", 5);
            assertThat(previous).singleElement().satisfies(hit ->
                    assertThat(hit.originalUri()).contains(URI.create("https://wiki.example.org/dqf/old")));

            Path staging = Files.writeString(directory.resolve("sync.tmp"), content.formatted("new"));
            Files.setLastModifiedTime(staging, Files.getLastModifiedTime(note));
            Files.move(staging, note, StandardCopyOption.REPLACE_EXISTING);

            assertThat(index.search("дежурный", 5)).singleElement().satisfies(hit -> {
                assertThat(hit.originalUri()).contains(URI.create("https://wiki.example.org/dqf/new"));
                assertThat(hit.fragment()).isEqualTo(previous.getFirst().fragment());
            });
        }
    }

    @Test
    void rollsBackPartialUpdatesAndSearchWorksAfterTheNoteIsRestored() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));
        String content = "Светофор показан на схеме.";
        Path note = write(vault, "Stable.md", content);

        try (var index = new MarkdownIndex(vault.toString(), "")) {
            var previous = index.search("светофор", 5);
            assertThat(previous).hasSize(1);

            Files.write(note, new byte[] {(byte) 0xff});
            assertThatThrownBy(() -> index.search("светофор", 5)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Не удалось обновить индекс");

            Files.writeString(note, content);
            assertThat(index.search("светофор", 5)).containsExactlyElementsOf(previous);
        }
    }

    @Test
    void reportsRefreshFailureAndRecoversAfterAFailedRebuild() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));
        write(vault, "Stable.md", "Меридиан используется в расчёте.");

        try (var index = new MarkdownIndex(vault.toString(), "")) {
            var previous = index.search("меридиан", 5);
            assertThat(previous).hasSize(1);
            Path broken = Files.write(vault.resolve("Invalid.md"), new byte[] {(byte) 0xff});

            assertThatThrownBy(index::rebuild).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Не удалось построить индекс");
            assertThatThrownBy(() -> index.search("меридиан", 5)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Не удалось обновить индекс");

            Files.delete(broken);
            index.rebuild();
            assertThat(index.search("меридиан", 5)).containsExactlyElementsOf(previous);
        }
    }

    @Test
    void preservesProseBetweenLeadingMarkdownHorizontalRules() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));
        write(vault, "History.md", """
                ---
                # История

                Подтверждённый меридиан.

                ---
                Следующая часть.
                """);

        try (var index = new MarkdownIndex(vault.toString(), "")) {
            assertThat(index.search("меридиан", 5)).singleElement().satisfies(hit ->
                    assertThat(hit.fragment()).contains("Подтверждённый меридиан."));
        }
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void refusesFilesOrParentsReplacedBySymlinksAfterTraversal() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));
        write(vault, "Direct.md", "Локальная заметка.");
        write(vault, "Folder/Nested.md", "Вложенная заметка.");
        write(directory, "outside/Nested.md", "Файл за пределами хранилища.");

        var reader = new MarkdownVault(vault.toString(), "");
        Path root = reader.root();
        Path direct = root.resolve("Direct.md");
        Path nested = root.resolve("Folder/Nested.md");
        assertThat(reader.notes(root)).containsExactlyInAnyOrder(direct, nested);

        Files.delete(direct);
        Files.createSymbolicLink(direct, directory.resolve("outside/Nested.md"));
        Files.delete(nested);
        Files.delete(nested.getParent());
        Files.createSymbolicLink(nested.getParent(), directory.resolve("outside"));

        assertThatThrownBy(() -> MarkdownVault.readBytes(root, direct)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> MarkdownVault.readBytes(root, nested)).isInstanceOf(IOException.class);
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void searchesOnlyVisibleMarkdownAndKeepsTheLocalLinkWhenTheOriginalIsInvalid() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));
        write(vault, "Работа/DQF/Яндекс Вики/Локальная копия.MD", """
                ---
                source_url: file:///unavailable
                ---
                Кварц упомянут в локальной копии.
                """);
        write(vault, ".obsidian/Settings.md", "Кварц упомянут в служебном каталоге.");
        write(vault, ".Hidden.md", "Кварц упомянут в скрытом файле.");
        write(vault, "Attachment.txt", "Кварц упомянут во вложении.");
        write(directory, "Outside.md", "Кварц упомянут за пределами хранилища.");
        Files.createSymbolicLink(vault.resolve("Linked.md"), directory.resolve("Outside.md"));

        try (var index = new MarkdownIndex(vault.toString(), "")) {
            assertThat(index.search("\"кварц\" OR *", 5)).singleElement().satisfies(hit -> {
                assertThat(hit.fragment()).contains("упомянут в локальной копии");
                assertThat(hit.originalUri()).isEmpty();
                assertThat(hit.noteUri().getQuery()).endsWith("Яндекс Вики/Локальная копия.MD");
            });
            assertThat(index.search("???", 5)).isEmpty();
        }
    }

    private static Path write(Path vault, String relativePath, String content) throws IOException {
        Path note = vault.resolve(relativePath);
        Files.createDirectories(note.getParent());
        return Files.writeString(note, content);
    }
}
