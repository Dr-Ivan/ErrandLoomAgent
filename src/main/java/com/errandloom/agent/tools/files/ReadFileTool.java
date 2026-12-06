package com.errandloom.agent.tools.files;

import com.errandloom.agent.core.Tool;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

public final class ReadFileTool implements Tool {
    private static final Definition DEFINITION = new Definition(
            "read_file",
            "Прочитать текстовый UTF-8 файл в рабочей папке. Максимум 8 КиБ.",
            Map.of("path", new Parameter("Путь к файлу относительно рабочей папки.", true)));

    private final WorkspacePaths workspace;
    private final ProjectInstructions instructions;

    public ReadFileTool(Path workspace) throws IOException {
        this(new WorkspacePaths(workspace), null);
    }

    ReadFileTool(WorkspacePaths workspace, ProjectInstructions instructions) {
        this.workspace = workspace;
        this.instructions = instructions;
    }

    @Override
    public Definition definition() {
        return DEFINITION;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        Path file = workspace.resolveFile(arguments.get("path"));
        String text = WorkspaceText.read(file);
        if (instructions != null) {
            instructions.prepare(file.getParent());
        }
        return text;
    }
}
