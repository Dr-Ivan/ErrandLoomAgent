package com.errandloom.agent.sandbox;

import com.errandloom.agent.tools.files.WorkspaceSnapshot;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;

final class SandboxInput implements AutoCloseable {
    private final Path directory = Files.createTempDirectory("errandloom-shell-");

    SandboxInput() throws IOException {}

    Path prepare(Path workspace, String scriptName, String command) throws IOException {
        Path payload = Files.createDirectory(directory.resolve("input"));
        Files.writeString(payload.resolve(scriptName), command);
        WorkspaceSnapshot.copy(workspace, payload.resolve("workspace"));
        if (Files.getFileStore(payload).supportsFileAttributeView("posix")) {
            try (var tree = Files.walk(payload)) {
                for (Path path : tree.toList()) {
                    String permissions = Files.isDirectory(path) ? "rwxr-xr-x" : "rw-r--r--";
                    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
                }
            } catch (UncheckedIOException exception) {
                throw exception.getCause();
            }
        }
        return payload;
    }

    @Override
    public void close() throws IOException {
        List<Path> paths;
        try (var tree = Files.walk(directory)) {
            paths = tree.sorted(Comparator.comparingInt(Path::getNameCount).reversed()).toList();
        } catch (UncheckedIOException exception) {
            throw exception.getCause();
        }
        for (Path path : paths) {
            Files.delete(path);
        }
    }
}
