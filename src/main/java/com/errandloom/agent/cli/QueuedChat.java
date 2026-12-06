package com.errandloom.agent.cli;

import com.errandloom.agent.memory.PostgresMemory;
import com.errandloom.agent.storage.AgentDatabase;
import com.errandloom.agent.tasks.Task;
import com.errandloom.agent.tasks.TaskStore;
import com.errandloom.agent.tools.assist.ToolInput;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class QueuedChat {
    private static final String HELP = """
            Введи поручение или команду.
            /tasks — поручения текущей сессии
            /status <UUID> — статус и результат
            /wait <UUID> — подождать результат до 30 секунд
            /new, /resume <UUID> — выбрать сессию
            /remember <факт>, /forget <UUID> — работа с памятью
            /exit — завершить работу с очередью
            """;

    private QueuedChat() {}

    static int run(AgentDatabase database, String workspace, UUID resume, Console console) throws IOException {
        var sessions = new PostgresMemory(database);
        var tasks = new TaskStore(database, workspace);
        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        boolean interactive = console != null && console.isTerminal();
        UUID session = sessions.openSession(workspace, resume);
        System.out.println("Сессия: " + session);
        System.out.print(HELP);
        while (!Thread.currentThread().isInterrupted()) {
            String line = interactive ? console.readLine("> ") : reader.readLine();
            if (line == null || "/exit".equals(line.strip())) {
                return 0;
            }
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.strip().split("\\s+", 2);
            String parameter = parts.length == 2 ? parts[1] : "";
            try {
                switch (parts[0]) {
                    case "/help" -> System.out.print(HELP);
                    case "/new", "/resume" -> {
                        session = sessions.openSession(workspace, parts[0].equals("/new") ? null : ToolInput.uuid(parameter));
                        System.out.println("Сессия: " + session);
                    }
                    case "/tasks" -> {
                        var recent = tasks.recent(session);
                        if (recent.isEmpty()) {
                            System.out.println("В этой сессии пока нет поручений.");
                        }
                        for (var task : recent) {
                            System.out.println(task.id() + " " + task.status().value());
                        }
                    }
                    case "/status", "/wait" -> {
                        UUID taskId = ToolInput.uuid(parameter);
                        Task task = parts[0].equals("/wait") ? waitFor(tasks, taskId) : find(tasks, taskId);
                        show(task);
                    }
                    default -> show(tasks.submit(session, line));
                }
            } catch (IOException | IllegalArgumentException exception) {
                System.err.println(exception.getMessage());
            }
        }
        return 0;
    }

    private static Task waitFor(TaskStore tasks, UUID id) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        Task task = find(tasks, id);
        while (!task.status().finished() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            }
            task = find(tasks, id);
        }
        return task;
    }

    private static Task find(TaskStore tasks, UUID id) throws IOException {
        return tasks.find(id).orElseThrow(() -> new IOException("Поручение не найдено в этой рабочей папке."));
    }

    private static void show(Task task) {
        System.out.println(TaskStore.clean(task.describe()));
    }
}
