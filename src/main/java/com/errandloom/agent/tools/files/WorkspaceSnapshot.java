package com.errandloom.agent.tools.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

public final class WorkspaceSnapshot {
    static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ENTRIES = 512;
    private static final int MAX_DEPTH = 16;

    private final WorkspacePaths workspace;
    private int remainingEntries = MAX_ENTRIES;
    private int remainingBytes = MAX_BYTES;

    private WorkspaceSnapshot(WorkspacePaths workspace) {
        this.workspace = workspace;
    }

    public static void copy(Path source, Path destination) throws IOException {
        var workspace = new WorkspacePaths(source);
        Path target = destination.getParent().toRealPath().resolve(destination.getFileName());
        if (target.startsWith(workspace.root())) {
            throw new IOException("Снимок должен находиться вне рабочей папки.");
        }
        new WorkspaceSnapshot(workspace).copyDirectory(workspace.root(), target, 0);
    }

    private void copyDirectory(Path from, Path to, int depth) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("Превышена глубина рабочего каталога для песочницы.");
        }
        var listing = workspace.scanDirectory(from, remainingEntries);
        if (listing.truncated()) {
            throw new IOException("Слишком много файлов и каталогов для песочницы.");
        }
        remainingEntries -= listing.children().size();
        Files.createDirectory(to);
        for (var child : listing.children()) {
            String relative = workspace.relative(child.path());
            Path target = to.resolve(child.path().getFileName());
            if (child.directory()) {
                copyDirectory(workspace.resolve(relative), target, depth + 1);
            } else {
                copyFile(workspace.resolveFile(relative), target);
            }
        }
    }

    private void copyFile(Path from, Path to) throws IOException {
        try (var input = Files.newInputStream(from, LinkOption.NOFOLLOW_LINKS)) {
            byte[] contents = input.readNBytes(remainingBytes + 1);
            if (contents.length > remainingBytes) {
                throw new IOException("Превышен объём файлов для песочницы.");
            }
            Files.write(to, contents);
            remainingBytes -= contents.length;
        }
    }
}
