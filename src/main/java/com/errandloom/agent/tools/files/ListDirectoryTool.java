package com.errandloom.agent.tools.files;


import com.errandloom.agent.core.Tool;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

public final class ListDirectoryTool implements Tool {
    private static final Definition DEFINITION =
            new Definition("list_directory", "Показать имена файлов и папок в рабочем каталоге.");
    private static final int MAX_ENTRIES = 100;

    private final WorkspacePaths workspace;

    public ListDirectoryTool(Path root) throws IOException {
        this(new WorkspacePaths(root));
    }

    ListDirectoryTool(WorkspacePaths workspace) {
        this.workspace = workspace;
    }

    @Override
    public Definition definition() {
        return DEFINITION;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        if (!arguments.isEmpty()) {
            throw new IllegalArgumentException("list_directory не принимает аргументы.");
        }

        var listing = workspace.scanDirectory(workspace.resolve("."), MAX_ENTRIES);
        var names = listing.children().stream()
                .map(child -> WorkspacePaths.displayName(child.path()))
                .toList();
        if (names.isEmpty() && !listing.truncated()) {
            return "Рабочий каталог пуст.";
        }
        String output = String.join("\n", names);
        return listing.truncated() ? output + "\nСписок сокращён." : output;
    }
}
