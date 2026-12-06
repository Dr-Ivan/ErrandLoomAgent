package com.errandloom.agent.tools.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorkspaceSnapshotTest {
    @TempDir
    Path temp;

    @Test
    void copiesVisibleFilesAndSkipsProtectedPaths() throws IOException {
        Path workspace = Files.createDirectory(temp.resolve("work"));
        Path docs = Files.createDirectory(workspace.resolve("с папкой"));
        Files.writeString(docs.resolve("заметка.txt"), "Входные данные");
        Files.writeString(docs.resolve(".ENV.local"), "fixture secret");
        Files.writeString(workspace.resolve(".env.example"), "PLACEHOLDER=");
        Files.writeString(workspace.resolve(".env"), "fixture secret");
        Files.createDirectory(workspace.resolve(".git"));

        Path snapshot = temp.resolve("snapshot");
        WorkspaceSnapshot.copy(workspace, snapshot);

        assertEquals("Входные данные", Files.readString(snapshot.resolve("с папкой/заметка.txt")));
        assertEquals("PLACEHOLDER=", Files.readString(snapshot.resolve(".env.example")));
        assertFalse(Files.exists(snapshot.resolve(".git")));
        assertFalse(Files.exists(snapshot.resolve(".env")));
        assertFalse(Files.exists(snapshot.resolve("с папкой/.ENV.local")));
    }

    @Test
    void rejectsInputAboveSnapshotByteLimit() throws IOException {
        Path workspace = Files.createDirectory(temp.resolve("work"));
        Path file = workspace.resolve("large.dat");
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            channel.position(WorkspaceSnapshot.MAX_BYTES);
            channel.write(ByteBuffer.wrap(new byte[] {1}));
        }

        assertThrows(IOException.class, () -> WorkspaceSnapshot.copy(workspace, temp.resolve("snapshot")));
    }

    @Test
    void refusesToCopyWorkspaceIntoItself() throws IOException {
        Path workspace = Files.createDirectory(temp.resolve("work"));

        assertThrows(IOException.class, () -> WorkspaceSnapshot.copy(workspace, workspace.resolve("snapshot")));
        assertFalse(Files.exists(workspace.resolve("snapshot")));
    }
}
