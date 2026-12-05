package com.errandloom.agent.cli;


import com.errandloom.agent.core.AgentLoop;
import com.errandloom.agent.core.Tool;
import com.errandloom.agent.gateway.DemoModelGateway;
import com.errandloom.agent.gateway.HttpModelGateway;
import com.errandloom.agent.mcp.GitHubMcp;
import com.errandloom.agent.observability.AgentTelemetry;
import com.errandloom.agent.sandbox.DockerSandbox;
import com.errandloom.agent.tools.files.ListDirectoryTool;
import com.errandloom.agent.tools.files.ListTreeTool;
import com.errandloom.agent.tools.files.ReadFileTool;
import com.errandloom.agent.tools.files.WorkspaceSession;
import com.errandloom.agent.tools.shell.RunShellTool;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class Main {
    private static final Set<String> GATEWAY_OPTIONS = Set.of("--shell", "--mcp");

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
        boolean useGateway = args.length > 0 && "--gateway".equals(args[0]);
        int workspaceIndex = args.length - 1;
        if (workspaceIndex < (useGateway ? 1 : 0) || (!useGateway && workspaceIndex != 0)
                || GATEWAY_OPTIONS.contains(args[workspaceIndex]) || "--gateway".equals(args[workspaceIndex])) {
            return usageError();
        }
        var options = new HashSet<String>();
        for (int index = 1; index < workspaceIndex; index++) {
            if (!GATEWAY_OPTIONS.contains(args[index]) || !options.add(args[index])) {
                return usageError();
            }
        }

        Path workspace;
        try {
            workspace = Path.of(args[workspaceIndex]);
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
            var tools = new ArrayList<>(session.tools());
            if (options.contains("--shell")) {
                tools.add(new RunShellTool(new DockerSandbox(workspace)));
            }
            try (var telemetry = AgentTelemetry.fromEnvironment();
                 var gateway = HttpModelGateway.fromEnvironment(telemetry);
                 var mcp = options.contains("--mcp") ? GitHubMcp.fromEnvironment() : null) {
                if (mcp != null) {
                    tools.add(mcp.tool());
                }
                answer = new AgentLoop(session.contextualize(gateway), tools, 3, telemetry).run(request);
            }
        } else {
            var tools = List.<Tool>of(
                    new ListDirectoryTool(workspace), new ReadFileTool(workspace), new ListTreeTool(workspace));
            answer = new AgentLoop(new DemoModelGateway(), tools, 3).run(request);
        }
        System.out.println(answer.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "?"));
        return 0;
    }

    private static int usageError() {
        System.err.println("Формат запуска: [--gateway [--shell] [--mcp]] <рабочая-папка>.");
        return 2;
    }
}
