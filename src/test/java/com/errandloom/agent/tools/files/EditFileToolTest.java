package com.errandloom.agent.tools.files;

import com.errandloom.agent.core.Tool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

class EditFileToolTest {
    @TempDir
    Path testDirectory;
    private WorkspacePaths workspace;
    private ProjectInstructions instructions;
    private Path file;

    @BeforeEach
    void setUp() throws IOException {
        workspace = new WorkspacePaths(Files.createDirectory(testDirectory.resolve("workspace")));
        instructions = new ProjectInstructions(workspace);
        file = workspace.root().resolve("notes.txt");
    }

    @Test
    void replacesOneExactFragmentAfterApprovalAndPreservesLineEndings() throws IOException {
        Files.writeString(file, "Вступление\r\nСтарый заголовок\r\nТекст.\r\n");
        var preview = new AtomicReference<EditApproval.Preview>();
        var edit = new EditFileTool(workspace, instructions, proposed -> {
            assertEquals("Вступление\r\nСтарый заголовок\r\nТекст.\r\n", Files.readString(file));
            preview.set(proposed);
            return true;
        });

        assertEquals("Правка применена.", edit.execute(arguments("notes.txt", "Старый заголовок", "Готовый заголовок")));
        assertEquals(new EditApproval.Preview("notes.txt", 2, "Старый заголовок", "Готовый заголовок"), preview.get());
        assertEquals("Вступление\r\nГотовый заголовок\r\nТекст.\r\n", Files.readString(file));
        try (var entries = Files.list(workspace.root())) {
            assertEquals(1, entries.count());
        }
    }

    @Test
    void leavesTheFileUnchangedWhenApprovalIsDenied() throws IOException {
        Files.writeString(file, "Черновик.");
        var edit = new EditFileTool(workspace, instructions, proposed -> false);

        var error = assertThrows(Tool.Rejected.class,
                () -> edit.execute(arguments("notes.txt", "Черновик", "Готово")));
        assertEquals("Владелец не подтвердил правку.", error.getMessage());
        assertEquals("Черновик.", Files.readString(file));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"Пример.|Другой", "***|**", "две две|две"})
    void rejectsMissingAndAmbiguousMatchesBeforeApproval(String contents, String oldText) throws IOException {
        Files.writeString(file, contents);
        var edit = new EditFileTool(workspace, instructions, ignored -> fail("Ожидался отказ до предпросмотра"));

        assertThrows(Tool.Rejected.class, () -> edit.execute(arguments("notes.txt", oldText, "замена")));
        assertEquals(contents, Files.readString(file));
    }

    @Test
    void rejectsAnOversizedReplacementBeforeApproval() throws IOException {
        Files.writeString(file, "исходник");
        var edit = new EditFileTool(workspace, instructions, ignored -> fail("Ожидался отказ до предпросмотра"));

        assertThrows(IOException.class, () -> edit.execute(arguments("notes.txt", "исходник", "я".repeat(5000))));
        assertEquals("исходник", Files.readString(file));
    }

    @Test
    void rejectsAnEditIfTheFileChangedDuringApproval() throws IOException {
        Files.writeString(file, "Исходник.");
        var edit = new EditFileTool(workspace, instructions, ignored -> {
            Files.writeString(file, "Изменение владельца.");
            return true;
        });

        var error = assertThrows(Tool.Rejected.class,
                () -> edit.execute(arguments("notes.txt", "Исходник", "Правка")));
        assertEquals("Файл изменился после предпросмотра. Сформируй правку заново.", error.getMessage());
        assertEquals("Изменение владельца.", Files.readString(file));
    }

    @Test
    void rejectsAnEditIfProjectRulesChangedDuringApproval() throws IOException {
        Files.writeString(file, "Исходник.");
        Path rules = Files.writeString(workspace.root().resolve("AGENTS.md"), "Первая версия.");
        instructions.prepare(workspace.root());
        instructions.markSent();
        var edit = new EditFileTool(workspace, instructions, ignored -> {
            Files.writeString(rules, "Обновлённые инструкции.");
            return true;
        });

        assertThrows(Tool.Rejected.class, () -> edit.execute(arguments("notes.txt", "Исходник", "Правка")));
        assertEquals("Исходник.", Files.readString(file));
        assertEquals("Обновлённые инструкции.", instructions.snapshot().getFirst().text());
        instructions.markSent();
    }

    @Test
    void rejectsSensitiveAndOutsidePathsBeforeApproval() throws IOException {
        Path privateFile = Files.writeString(workspace.root().resolve(".env"), "FIXTURE=original");
        Path outside = Files.writeString(testDirectory.resolve("outside.txt"), "original");
        var edit = new EditFileTool(workspace, instructions, ignored -> fail("Путь не должен попасть в предпросмотр"));

        assertThrows(IllegalArgumentException.class, () -> edit.execute(arguments(".env", "original", "updated")));
        assertThrows(IllegalArgumentException.class,
                () -> edit.execute(arguments("../outside.txt", "original", "updated")));
        assertEquals("FIXTURE=original", Files.readString(privateFile));
        assertEquals("original", Files.readString(outside));
    }

    @Test
    void preservesFileAccessAttributesOnTheCurrentPlatform() throws IOException {
        Files.writeString(file, "Текст.");
        var dos = Files.getFileAttributeView(file, DosFileAttributeView.class);
        var fileStore = Files.getFileStore(file);
        var permissions = PosixFilePermissions.fromString("rw-r-----");
        if (fileStore.supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, permissions);
        }
        if (fileStore.supportsFileAttributeView("dos")) {
            dos.setHidden(true);
        }
        var edit = new EditFileTool(workspace, instructions, ignored -> true);

        edit.execute(arguments("notes.txt", "Текст", "Готово"));

        assertEquals("Готово.", Files.readString(file));
        if (fileStore.supportsFileAttributeView("posix")) {
            assertEquals(permissions, Files.getPosixFilePermissions(file));
        }
        if (fileStore.supportsFileAttributeView("dos")) {
            assertEquals(true, dos.readAttributes().isHidden());
        }
    }

    private static Map<String, String> arguments(String path, String oldText, String newText) {
        return Map.of("path", path, "old_text", oldText, "new_text", newText);
    }
}
