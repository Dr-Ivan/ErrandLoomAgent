package com.errandloom.agent.cli;


import com.errandloom.agent.core.AgentLoop;
import com.errandloom.agent.core.Tool;
import com.errandloom.agent.gateway.DemoModelGateway;
import com.errandloom.agent.gateway.HttpModelGateway;
import com.errandloom.agent.mcp.GitHubMcp;
import com.errandloom.agent.memory.MemoryService;
import com.errandloom.agent.memory.PostgresMemory;
import com.errandloom.agent.memory.TurnContext;
import com.errandloom.agent.observability.AgentTelemetry;
import com.errandloom.agent.sandbox.DockerSandbox;
import com.errandloom.agent.storage.AgentDatabase;
import com.errandloom.agent.tools.assist.AppliedTools;
import com.errandloom.agent.tools.files.ListDirectoryTool;
import com.errandloom.agent.tools.files.ListTreeTool;
import com.errandloom.agent.tools.files.ReadFileTool;
import com.errandloom.agent.tools.files.WorkspaceSession;
import com.errandloom.agent.tools.reminder.ReminderWatch;
import com.errandloom.agent.tools.shell.RunShellTool;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class Main {
    private static final Set<String> GATEWAY_OPTIONS = Set.of("--shell", "--mcp", "--chat", "--assist");
    private static final String WATCH_REMINDERS = "--watch-reminders";
    private static final String LIST_SESSIONS = "--list-sessions";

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
        if (args.length > 0 && WATCH_REMINDERS.equals(args[0])) {
            return watchReminders(args);
        }
        if (args.length > 0 && LIST_SESSIONS.equals(args[0])) {
            return listSessions(args);
        }
        boolean useGateway = args.length > 0 && "--gateway".equals(args[0]);
        int workspaceIndex = args.length - 1;
        if (workspaceIndex < (useGateway ? 1 : 0) || (!useGateway && workspaceIndex != 0)
                || GATEWAY_OPTIONS.contains(args[workspaceIndex]) || "--gateway".equals(args[workspaceIndex])
                || "--session".equals(args[workspaceIndex]) || WATCH_REMINDERS.equals(args[workspaceIndex])
                || LIST_SESSIONS.equals(args[workspaceIndex])) {
            return usageError();
        }
        var options = new HashSet<String>();
        UUID resume = null;
        for (int index = 1; index < workspaceIndex; index++) {
            if ("--session".equals(args[index])) {
                if (resume != null || ++index >= workspaceIndex) {
                    return usageError();
                }
                try {
                    resume = parseId(args[index]);
                } catch (IllegalArgumentException exception) {
                    return usageError();
                }
            } else if (!GATEWAY_OPTIONS.contains(args[index]) || !options.add(args[index])) {
                return usageError();
            }
        }
        if (resume != null && !options.contains("--chat")) {
            return usageError();
        }

        Path workspace;
        try {
            workspace = Path.of(args[workspaceIndex]);
        } catch (InvalidPathException exception) {
            System.err.println("Путь к рабочей папке недопустим.");
            return 2;
        }

        Console console = System.console();
        if (options.contains("--chat")) {
            return runChat(workspace, options, resume, console);
        }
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
            var approval = new ConsoleEditApproval(console);
            var session = new WorkspaceSession(workspace, approval, System.getenv("ERRANDLOOM_SKILL"));
            var tools = gatewayTools(workspace, session, options);
            try (var telemetry = AgentTelemetry.fromEnvironment();
                 var gateway = HttpModelGateway.fromEnvironment(telemetry);
                 var applied = options.contains("--assist") ? AppliedTools.fromEnvironment(workspace, approval::confirmAction) : null;
                 var mcp = options.contains("--mcp") ? GitHubMcp.fromEnvironment() : null) {
                if (applied != null) {
                    tools.addAll(applied.tools());
                }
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
        printAnswer(answer);
        return 0;
    }

    private static int runChat(Path workspace, Set<String> options, UUID resume, Console console) throws IOException {
        Path root = workspace.toRealPath();
        if (!Files.isDirectory(root)) {
            throw new IOException("Рабочая папка для диалога должна быть каталогом.");
        }
        String scope = root.toString();
        var store = PostgresMemory.fromEnvironment();
        int limit = TurnContext.limitFromEnvironment();
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        boolean interactive = console != null && console.isTerminal();
        var approval = new ConsoleEditApproval(console);
        try (var telemetry = AgentTelemetry.fromEnvironment();
             var gateway = HttpModelGateway.fromEnvironment(telemetry);
             var applied = options.contains("--assist") ? AppliedTools.fromEnvironment(root, approval::confirmAction) : null;
             var mcp = options.contains("--mcp") ? GitHubMcp.fromEnvironment() : null) {
            UUID id = store.openSession(scope, resume);
            var memory = new MemoryService(scope, store, gateway, telemetry);
            System.out.println("Сессия: " + id);
            System.out.println("Введи поручение. Команды /remember <факт>, /forget <ID>, /exit.");
            while (true) {
                String line = interactive ? console.readLine("> ") : input.readLine();
                if (line == null || "/exit".equals(line.strip())) {
                    return 0;
                }
                if (line.isBlank()) {
                    continue;
                }
                try {
                    String command = line.strip();
                    String[] words = command.split("\\s+", 2);
                    String parameter = words.length == 2 ? words[1] : "";
                    switch (words[0]) {
                        case "/remember" -> System.out.println("Сохранено в памяти: " + memory.remember(parameter));
                        case "/forget" -> System.out.println(memory.forget(parseId(parameter))
                                ? "Запись удалена." : "Запись не найдена в этой рабочей папке.");
                        default -> {
                            try (var turn = store.beginTurn(scope, id)) {
                                var context = new TurnContext(turn.snapshot(), memory, gateway, telemetry, line, limit);
                                var workspaceSession = new WorkspaceSession(root, approval,
                                        System.getenv("ERRANDLOOM_SKILL"));
                                var tools = gatewayTools(root, workspaceSession, options);
                                if (applied != null) {
                                    tools.addAll(applied.tools());
                                }
                                if (mcp != null) {
                                    tools.add(mcp.tool());
                                }
                                String answer = new AgentLoop(workspaceSession.contextualize(context), tools, 3,
                                        telemetry).run(line);
                                try {
                                    turn.save(line, answer, context.summary());
                                } catch (IOException exception) {
                                    System.err.println("Ответ получен. Сохранить ход в сессию не удалось.");
                                }
                                printAnswer(answer);
                            }
                        }
                    }
                } catch (IOException | IllegalArgumentException | IllegalStateException exception) {
                    System.err.println(exception.getMessage());
                }
            }
        }
    }

    private static int watchReminders(String[] args) throws IOException {
        if (args.length != 2 || args[1].startsWith("--")) {
            return usageError();
        }
        Path root = existingWorkspace(args[1]);
        ReminderWatch.run(AgentDatabase.fromEnvironment(), root.toString(), System.out);
        return 0;
    }

    private static int listSessions(String[] args) throws IOException {
        if (args.length != 2 || args[1].startsWith("--")) {
            return usageError();
        }
        String scope = existingWorkspace(args[1]).toString();
        var sessions = PostgresMemory.fromEnvironment().listSessions(scope);
        System.out.println(new JsonMapper().writeValueAsString(sessions));
        return 0;
    }

    private static Path existingWorkspace(String path) throws IOException {
        Path root;
        try {
            root = Path.of(path).toRealPath();
        } catch (InvalidPathException exception) {
            throw new IOException("Путь к рабочей папке недопустим.");
        }
        if (!Files.isDirectory(root)) {
            throw new IOException("Рабочая папка должна быть каталогом.");
        }
        return root;
    }

    private static ArrayList<Tool> gatewayTools(Path workspace, WorkspaceSession session, Set<String> options) {
        var tools = new ArrayList<>(session.tools());
        if (options.contains("--shell")) {
            tools.add(new RunShellTool(new DockerSandbox(workspace)));
        }
        return tools;
    }

    private static UUID parseId(String text) {
        try {
            UUID id = UUID.fromString(text);
            if (id.toString().equalsIgnoreCase(text)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // Report the required format without echoing the input.
        }
        throw new IllegalArgumentException("Укажи идентификатор UUID.");
    }

    private static void printAnswer(String answer) {
        System.out.println(answer.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "?"));
    }

    private static int usageError() {
        System.err.println("Формат запуска: [--gateway [--shell] [--mcp] [--assist] [--chat [--session UUID]]] <рабочая-папка>.");
        System.err.println("Напоминания: --watch-reminders <рабочая-папка>.");
        System.err.println("Сохранённые сессии: --list-sessions <рабочая-папка>.");
        return 2;
    }
}
