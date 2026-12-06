package com.errandloom.agent.core;

import com.errandloom.agent.observability.AgentTelemetry;
import io.opentelemetry.api.trace.SpanKind;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class AgentLoop {
    private final ModelGateway gateway;
    private final Map<String, RegisteredTool> toolsByName;
    private final List<Tool.Definition> toolDefinitions;
    private final int maxToolCalls;
    private final AgentTelemetry telemetry;

    public AgentLoop(ModelGateway gateway, List<Tool> tools, int maxToolCalls) {
        this(gateway, tools, maxToolCalls, AgentTelemetry.noop());
    }

    public AgentLoop(ModelGateway gateway, List<Tool> tools, int maxToolCalls, AgentTelemetry telemetry) {
        if (maxToolCalls < 0) {
            throw new IllegalArgumentException("Лимит вызовов инструментов должен быть неотрицательным.");
        }
        this.gateway = Objects.requireNonNull(gateway);
        var registeredTools = tools.stream()
                .map(tool -> new RegisteredTool(tool, tool.definition()))
                .toList();
        this.toolsByName = registeredTools.stream()
                .collect(Collectors.toUnmodifiableMap(tool -> tool.definition().name(), Function.identity()));
        this.toolDefinitions = registeredTools.stream().map(RegisteredTool::definition).toList();
        this.maxToolCalls = maxToolCalls;
        this.telemetry = Objects.requireNonNull(telemetry);
    }

    public String run(String request) throws IOException {
        if (request.isBlank()) {
            throw new IllegalArgumentException("Поручение должно содержать текст.");
        }
        try (var operation = telemetry.start("agent.run", SpanKind.INTERNAL)) {
            String answer = runRequest(request);
            operation.success();
            return answer;
        }
    }

    private String runRequest(String request) throws IOException {
        var history = new ArrayList<Message>();
        history.add(new Message.User(request));
        int remainingCalls = maxToolCalls;

        while (true) {
            Message.Assistant reply = gateway.complete(List.copyOf(history), toolDefinitions);
            switch (reply) {
                case Message.Answer answer -> {
                    return answer.text();
                }
                case Message.ToolRequest toolRequest -> {
                    var calls = toolRequest.calls();
                    if (calls.size() > remainingCalls) {
                        throw new IllegalStateException("Достигнут лимит вызовов инструментов.");
                    }
                    remainingCalls -= calls.size();
                    history.add(toolRequest);
                    for (Message.ToolCall call : calls) {
                        history.add(executeTool(call));
                    }
                }
            }
        }
    }

    private Message.ToolResult executeTool(Message.ToolCall call) {
        RegisteredTool registeredTool = toolsByName.get(call.name());
        try (var operation = telemetry.start("tool.call", SpanKind.INTERNAL)) {
            if (registeredTool == null) {
                operation.attribute("tool", "unknown");
                return new Message.ToolResult(call.id(), false, "Неизвестный инструмент.");
            }
            operation.attribute("tool", registeredTool.definition().name());
            registeredTool.definition().validateArguments(call.arguments());
            String output = registeredTool.tool().execute(call.arguments());
            operation.success();
            return new Message.ToolResult(call.id(), true, output);
        } catch (IllegalArgumentException exception) {
            return new Message.ToolResult(call.id(), false, "Инструмент получил недопустимые аргументы.");
        } catch (Tool.Rejected exception) {
            return new Message.ToolResult(call.id(), false, exception.getMessage());
        } catch (IOException exception) {
            return new Message.ToolResult(call.id(), false, "Инструмент не смог выполнить операцию.");
        }
    }

    private record RegisteredTool(Tool tool, Tool.Definition definition) {}
}
