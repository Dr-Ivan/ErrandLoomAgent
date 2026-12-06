package com.errandloom.agent.tools.files;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ListTreeToolTest {
    @TempDir
    Path testDirectory;
    private Path workspace;
    private ListTreeTool tool;

    @BeforeEach
    void prepareWorkspace() throws IOException {
        workspace = Files.createDirectory(testDirectory.resolve("workspace"));
        tool = new ListTreeTool(workspace);
    }

    @Test
    void listsSortedEntriesUpToThreeLevels() throws IOException {
        Files.createDirectories(workspace.resolve("notes/archive/older"));
        Files.createFile(workspace.resolve("notes/archive/older/hidden.txt"));
        Files.createFile(workspace.resolve("notes/plan.txt"));
        Files.createFile(workspace.resolve("book.txt"));
        Files.createFile(workspace.resolve("alpha.txt"));

        assertEquals(String.join("\n",
                "./", "  alpha.txt", "  book.txt", "  notes/", "    archive/", "      older/", "    plan.txt"),
                tool.execute(Map.of()));
    }

    @Test
    void startsAtTheRequestedSubdirectory() throws IOException {
        Path notes = Files.createDirectory(workspace.resolve("notes"));
        Files.createFile(notes.resolve("plan.txt"));
        Files.createFile(workspace.resolve("other.txt"));

        assertEquals("notes/\n  plan.txt", tool.execute(Map.of("path", "notes")));
    }

    @Test
    void rejectsAbsolutePathsAndPathsOutsideTheWorkspace() throws IOException {
        Path outside = Files.createDirectory(testDirectory.resolve("workspace-extra"));
        Files.createFile(outside.resolve("hidden.txt"));

        assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of("path", workspace.toAbsolutePath().toString())));
        assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of("path", "../workspace-extra")));
    }

    @Test
    void rejectsAFileAsTheStartOfTheTree() throws IOException {
        Files.createFile(workspace.resolve("sample.txt"));

        assertThrows(IOException.class, () -> tool.execute(Map.of("path", "sample.txt")));
    }

    @Test
    void hidesPrivateNamesAndKeepsTheEnvironmentTemplate() throws IOException {
        Path git = Files.createDirectory(workspace.resolve(".git"));
        Files.createFile(git.resolve("config"));
        Files.createFile(workspace.resolve(".ENV"));
        Files.createFile(workspace.resolve(".env.local"));
        Files.createFile(workspace.resolve(".env.example"));

        assertEquals("./\n  .env.example", tool.execute(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("path", ".git")));
    }

    @Test
    void skipsDirectoryLinksAndRejectsThemAsStartingPaths() throws IOException {
        Path outside = Files.createDirectory(testDirectory.resolve("outside"));
        Files.createFile(outside.resolve("secret.txt"));
        try {
            Files.createSymbolicLink(workspace.resolve("linked"), outside);
        } catch (IOException | UnsupportedOperationException exception) {
            assumeTrue(false, "Символические ссылки недоступны в этом окружении.");
        }

        assertEquals("./", tool.execute(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(Map.of("path", "linked")));
    }

    @Test
    void limitsEntriesAcrossTheWholeTree() throws IOException {
        for (String name : new String[] {"first", "second"}) {
            Path directory = Files.createDirectory(workspace.resolve(name));
            for (int index = 0; index < 55; index++) {
                Files.createFile(directory.resolve("file-" + index + ".txt"));
            }
        }

        String output = tool.execute(Map.of());

        assertEquals(102, output.lines().count());
        assertTrue(output.endsWith("\nСписок сокращён."));
    }

    @Test
    void limitsTheOutputInUtf8Bytes() throws IOException {
        String longName = "я".repeat(90);
        for (int index = 0; index < 60; index++) {
            Files.createFile(workspace.resolve(longName + index + ".txt"));
        }

        String output = tool.execute(Map.of());

        assertTrue(output.getBytes(StandardCharsets.UTF_8).length <= 8192);
        assertTrue(output.endsWith("\nСписок сокращён."));
    }
}
