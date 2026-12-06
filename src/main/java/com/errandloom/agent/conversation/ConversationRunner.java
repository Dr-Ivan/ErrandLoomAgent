package com.errandloom.agent.conversation;

import com.errandloom.agent.core.AgentLoop;
import com.errandloom.agent.core.Tool;
import com.errandloom.agent.gateway.HttpModelGateway;
import com.errandloom.agent.memory.MemoryService;
import com.errandloom.agent.memory.PostgresMemory;
import com.errandloom.agent.memory.TurnContext;
import com.errandloom.agent.observability.AgentTelemetry;
import com.errandloom.agent.tools.assist.ToolInput;
import com.errandloom.agent.tools.files.EditApproval;
import com.errandloom.agent.tools.files.WorkspaceSession;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

public final class ConversationRunner {
    private final Path workspace;
    private final PostgresMemory memoryStore;
    private final MemoryService memory;
    private final HttpModelGateway gateway;
    private final AgentTelemetry telemetry;
    private final EditApproval approval;
    private final List<Tool> extraTools;
    private final int contextLimit;

    public ConversationRunner(Path workspace, PostgresMemory memoryStore, HttpModelGateway gateway,
                              AgentTelemetry telemetry, EditApproval approval, List<Tool> extraTools) {
        this.workspace = workspace;
        this.memoryStore = memoryStore;
        this.memory = new MemoryService(workspace.toString(), memoryStore, gateway, telemetry);
        this.gateway = gateway;
        this.telemetry = telemetry;
        this.approval = approval;
        this.extraTools = List.copyOf(extraTools);
        this.contextLimit = TurnContext.limitFromEnvironment();
    }

    public Result run(UUID sessionId, String request, PostgresMemory.AfterWrite<String> afterWrite) throws IOException {
        String[] parts = request.strip().split("\\s+", 2);
        String parameter = parts.length == 2 ? parts[1] : "";
        return switch (parts[0]) {
            case "/remember" -> {
                var id = memory.remember(parameter, compose(afterWrite, ConversationRunner::remembered));
                yield new Result(remembered(id), true);
            }
            case "/forget" -> {
                boolean deleted = memory.forget(ToolInput.uuid(parameter), compose(afterWrite, ConversationRunner::forgotten));
                yield new Result(forgotten(deleted), true);
            }
            default -> runTurn(sessionId, request, afterWrite);
        };
    }

    private Result runTurn(UUID sessionId, String request, PostgresMemory.AfterWrite<String> afterWrite) throws IOException {
        try (var turn = memoryStore.beginTurn(workspace.toString(), sessionId)) {
            var context = new TurnContext(turn.snapshot(), memory, gateway, telemetry, request, contextLimit);
            var session = new WorkspaceSession(workspace, approval, System.getenv("ERRANDLOOM_SKILL"));
            var tools = new ArrayList<>(session.tools());
            tools.addAll(extraTools);
            String answer = new AgentLoop(session.contextualize(context), tools, 3, telemetry).run(request);
            try {
                turn.save(request, answer, context.summary(), afterWrite);
            } catch (IOException exception) {
                if (afterWrite != null) {
                    throw exception;
                }
                return new Result(answer, false);
            }
            return new Result(answer, true);
        }
    }

    private static String remembered(UUID id) {
        return "Сохранено в памяти: " + id;
    }

    private static String forgotten(boolean deleted) {
        return deleted ? "Запись удалена." : "Запись не найдена в этой рабочей папке.";
    }

    private static <T> PostgresMemory.AfterWrite<T> compose(PostgresMemory.AfterWrite<String> afterWrite,
                                                           Function<T, String> format) {
        return afterWrite == null ? null : (connection, result) -> afterWrite.save(connection, format.apply(result));
    }

    public record Result(String answer, boolean stored) {}
}
