package com.errandloom.agent.tools.files;

import com.errandloom.agent.core.Tool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class ListTreeTool implements Tool {
    private static final int MAX_DEPTH = 3;
    private static final int MAX_ENTRIES = 100;
    private static final int MAX_OUTPUT_BYTES = 8 * 1024;
    private static final String TRUNCATION_NOTICE = "\nСписок сокращён.";
    private static final Definition DEFINITION = new Definition(
            "list_tree",
            "Показать дерево папки до трёх уровней вложенности.",
            Map.of("path", new Parameter("Подкаталог относительно рабочей папки. По умолчанию корень.", false)));

    private final WorkspacePaths workspace;

    public ListTreeTool(Path root) throws IOException {
        this(new WorkspacePaths(root));
    }

    ListTreeTool(WorkspacePaths workspace) {
        this.workspace = workspace;
    }

    @Override
    public Definition definition() {
        return DEFINITION;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        Path directory = workspace.resolve(arguments.getOrDefault("path", "."));

        var entries = new ArrayList<String>();
        boolean truncated = appendChildren(directory, 1, entries);
        String heading = directory.equals(workspace.root()) ? "./" : WorkspacePaths.displayName(directory) + "/";
        return render(heading, entries, truncated);
    }

    private boolean appendChildren(Path directory, int depth, List<String> entries) throws IOException {
        var listing = workspace.scanDirectory(directory, MAX_ENTRIES);
        boolean truncated = listing.truncated();
        for (var child : listing.children()) {
            if (entries.size() == MAX_ENTRIES) {
                return true;
            }
            entries.add("  ".repeat(depth) + WorkspacePaths.displayName(child.path()) + (child.directory() ? "/" : ""));
            if (child.directory() && depth < MAX_DEPTH) {
                truncated |= appendChildren(child.path(), depth + 1, entries);
            }
        }
        return truncated;
    }

    private static String render(String heading, List<String> entries, boolean truncated) {
        var output = new StringBuilder(heading);
        int bytesLeft = MAX_OUTPUT_BYTES - (heading + TRUNCATION_NOTICE).getBytes(StandardCharsets.UTF_8).length;
        for (String entry : entries) {
            int lineBytes = 1 + entry.getBytes(StandardCharsets.UTF_8).length;
            if (lineBytes > bytesLeft) {
                truncated = true;
                break;
            }
            output.append('\n').append(entry);
            bytesLeft -= lineBytes;
        }
        if (truncated) {
            output.append(TRUNCATION_NOTICE);
        }
        return output.toString();
    }

}
