package com.errandloom.agent.tools.files;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ReadFileToolTest {
    @TempDir
    Path testDirectory;
    private Path workspace;
    private ReadFileTool tool;

    @BeforeEach
    void prepareWorkspace() throws IOException {
        workspace = Files.createDirectory(testDirectory.resolve("workspace"));
        tool = new ReadFileTool(workspace);
    }

    @Test
    void readsUtf8FileInSubdirectory() throws IOException {
        Path notes = Files.createDirectory(workspace.resolve("notes"));
        String text = "Первая строка.\nВторая строка.\n";
        Files.writeString(notes.resolve("sample.txt"), text);

        assertEquals(text, read("notes/sample.txt"));
    }

    @Test
    void rejectsBlankPath() {
        assertThrows(IllegalArgumentException.class, () -> read("  "));
    }

    @Test
    void rejectsAbsolutePathEvenInsideWorkspace() throws IOException {
        Path file = Files.writeString(workspace.resolve("sample.txt"), "Тестовый текст.");

        assertThrows(IllegalArgumentException.class, () -> read(file.toAbsolutePath().toString()));
    }

    @Test
    void rejectsExistingSiblingWithSameNamePrefix() throws IOException {
        Path sibling = Files.createDirectory(testDirectory.resolve("workspace-extra"));
        Files.writeString(sibling.resolve("sample.txt"), "Тестовый текст.");

        assertThrows(IllegalArgumentException.class, () -> read("../workspace-extra/sample.txt"));
    }

    @ParameterizedTest
    @ValueSource(strings = {".env", "config/.ENV.local", ".git/config"})
    void rejectsPrivateNames(String path) throws IOException {
        Path file = workspace.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "Тестовое значение.");

        assertThrows(IllegalArgumentException.class, () -> read(path));
    }

    @Test
    void readsEnvironmentTemplate() throws IOException {
        String template = "EXAMPLE_KEY=placeholder";
        Files.writeString(workspace.resolve(".env.example"), template);

        assertEquals(template, read(".env.example"));
    }

    @Test
    void rejectsDirectory() throws IOException {
        Files.createDirectory(workspace.resolve("notes"));

        assertThrows(IOException.class, () -> read("notes"));
    }

    @Test
    void readsAtByteLimitAndRejectsLargerFile() throws IOException {
        Path file = workspace.resolve("sample.txt");
        String text = "я".repeat(4 * 1024);
        Files.writeString(file, text);
        assertEquals(text, read("sample.txt"));

        Files.writeString(file, text + "a");
        var exception = assertThrows(IOException.class, () -> read("sample.txt"));
        assertEquals("Размер файла превышает 8 КиБ.", exception.getMessage());
    }

    @Test
    void rejectsMalformedUtf8() throws IOException {
        Files.write(workspace.resolve("sample.txt"), new byte[] {(byte) 0xC3, 0x28});

        assertThrows(CharacterCodingException.class, () -> read("sample.txt"));
    }

    @Test
    void rejectsLinkToAnotherDirectory() throws IOException {
        Path outside = Files.createDirectory(testDirectory.resolve("outside"));
        Files.writeString(outside.resolve("sample.txt"), "Тестовый текст.");
        try {
            Files.createSymbolicLink(workspace.resolve("linked"), outside);
        } catch (IOException | UnsupportedOperationException exception) {
            assumeTrue(false, "Символические ссылки недоступны в этом окружении.");
        }

        assertThrows(IllegalArgumentException.class, () -> read("linked/sample.txt"));
    }

    private String read(String path) throws IOException {
        return tool.execute(Map.of("path", path));
    }
}