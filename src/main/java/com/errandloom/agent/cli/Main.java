package com.errandloom.agent.cli;


import com.errandloom.agent.core.AgentLoop;
import com.errandloom.agent.core.Tool;
import com.errandloom.agent.gateway.DemoModelGateway;
import com.errandloom.agent.gateway.HttpModelGateway;
import com.errandloom.agent.tools.files.ListDirectoryTool;
import com.errandloom.agent.tools.files.ListTreeTool;
import com.errandloom.agent.tools.files.ReadFileTool;
import com.errandloom.agent.tools.files.WorkspaceSession;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;

public final class Main {
    private Main() {}

    public static void main(String[] args) {
        int status;
        try {
            status = run(args);
        } catch (IOException | IllegalStateException exception) {
            System.err.println(exception.getMessage());
            status = 1;
        }
        if (status != 0) {
            System.exit(status);
        }
    }

    private static int run(String[] args) throws IOException {
        boolean useGateway = args.length == 2 && "--gateway".equals(args[0]);
        if (!useGateway && (args.length != 1 || "--gateway".equals(args[0]))) {
            System.err.println("Формат запуска: [--gateway] <рабочая-папка>.");
            return 2;
        }

        Path workspace;
        try {
            workspace = Path.of(args[useGateway ? 1 : 0]);
        } catch (InvalidPathException exception) {
            System.err.println("Путь к рабочей папке недопустим.");
            return 2;
        }

        Console console = System.console();
        System.out.println(useGateway ? "Введи поручение для ErrandLoomAgent."
                : "Демо ErrandLoomAgent. Введи 'Покажи файлы'.");
        String request = console != null && console.isTerminal()
                ? console.readLine()
                : new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
        if (request == null || request.isBlank()) {
            System.err.println("Поручение должно содержать текст.");
            return 2;
        }

        String answer;
        if (useGateway) {
            var session = new WorkspaceSession(workspace, new ConsoleEditApproval(console), System.getenv("ERRANDLOOM_SKILL"));
            try (var gateway = HttpModelGateway.fromEnvironment()) {
                answer = new AgentLoop(session.contextualize(gateway), session.tools(), 3).run(request);
            }
        } else {
            var tools = List.<Tool>of(
                    new ListDirectoryTool(workspace), new ReadFileTool(workspace), new ListTreeTool(workspace));
            answer = new AgentLoop(new DemoModelGateway(), tools, 3).run(request);
        }
        System.out.println(answer.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "?"));
        return 0;
    }
}
