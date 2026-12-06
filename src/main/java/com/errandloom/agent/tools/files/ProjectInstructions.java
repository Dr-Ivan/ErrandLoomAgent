package com.errandloom.agent.tools.files;

import com.errandloom.agent.core.Tool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class ProjectInstructions {
    private static final String FILE_NAME = "AGENTS.md";
    private static final int MAX_FILES = 16;
    private static final int MAX_TOTAL_BYTES = 16 * 1024;

    private final WorkspacePaths workspace;
    private Map<Path, String> prepared = Map.of();
    private Map<Path, String> sent = Map.of();

    ProjectInstructions(WorkspacePaths workspace) {
        this.workspace = workspace;
    }

    boolean prepare(Path targetDirectory) throws IOException {
        var updated = new LinkedHashMap<>(prepared);
        Path directory = workspace.root();
        boolean ready = load(directory, updated);
        if (!targetDirectory.equals(directory)) {
            for (Path component : directory.relativize(targetDirectory)) {
                directory = directory.resolve(component);
                ready &= load(directory, updated);
            }
        }
        int bytes = updated.values().stream()
                .mapToInt(text -> text.getBytes(StandardCharsets.UTF_8).length)
                .sum();
        if (updated.size() > MAX_FILES || bytes > MAX_TOTAL_BYTES) {
            throw new Tool.Rejected("Превышен лимит контекста AGENTS.md.");
        }
        prepared = updated;
        return ready;
    }

    void markSent() {
        sent = Map.copyOf(prepared);
    }

    List<Instruction> snapshot() {
        var byScope = Comparator.comparingInt(Path::getNameCount).thenComparing(Path::toString);
        return prepared.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(byScope))
                .map(entry -> new Instruction(
                        workspace.relative(entry.getKey()),
                        workspace.relative(entry.getKey().resolve(FILE_NAME)),
                        entry.getValue()))
                .toList();
    }

    private boolean load(Path directory, Map<Path, String> updated) throws IOException {
        String text = null;
        try {
            Path file = workspace.resolveFile(workspace.relative(directory.resolve(FILE_NAME)));
            text = WorkspaceText.read(file);
        } catch (NoSuchFileException exception) {
            // An AGENTS.md file is optional in each directory.
        }
        if (text == null) {
            updated.remove(directory);
        } else {
            updated.put(directory, text);
        }
        return Objects.equals(sent.get(directory), text);
    }

    record Instruction(String directory, String source, String text) {}
}
