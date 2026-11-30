package ru.personalassistant.obsidian;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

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
    void keepsTheLastIndexWhenRebuildingFails() throws IOException {
        Path vault = Files.createDirectory(directory.resolve("vault"));
        write(vault, "Stable.md", "Меридиан используется в расчёте.");

        try (var index = new MarkdownIndex(vault.toString(), "")) {
            var previous = index.search("меридиан", 5);
            assertThat(previous).hasSize(1);
            Path broken = Files.write(vault.resolve("Invalid.md"), new byte[] {(byte) 0xff});

            assertThatThrownBy(index::rebuild).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Не удалось построить индекс");
            assertThat(index.search("меридиан", 5)).containsExactlyElementsOf(previous);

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

        assertThatThrownBy(() -> reader.readNote(root, direct)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> reader.readNote(root, nested)).isInstanceOf(IOException.class);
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

    private static void write(Path vault, String relativePath, String content) throws IOException {
        Path note = vault.resolve(relativePath);
        Files.createDirectories(note.getParent());
        Files.writeString(note, content);
    }
}
