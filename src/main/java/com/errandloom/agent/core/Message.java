package com.errandloom.agent.core;


import java.util.HashSet;
import java.util.List;
import java.util.Map;

public sealed interface Message {
    record SystemPolicy(String text) implements Message {}

    record WorkspaceContext(String json) implements Message {}

    record MemoryContext(String json) implements Message {}

    record User(String text) implements Message {}

    sealed interface Assistant extends Message {}

    sealed interface ToolRequest extends Assistant {
        List<ToolCall> calls();
    }

    record Answer(String text) implements Assistant {}

    record ToolCall(String id, String name, Map<String, String> arguments) implements ToolRequest {
        public ToolCall {
            if (id.isBlank() || name.isBlank()) {
                throw new IllegalArgumentException("Идентификатор вызова и имя инструмента обязательны.");
            }
            arguments = Map.copyOf(arguments);
        }

        @Override
        public List<ToolCall> calls() {
            return List.of(this);
        }
    }

    record ToolCalls(List<ToolCall> calls) implements ToolRequest {
        public ToolCalls {
            calls = List.copyOf(calls);
            if (calls.size() < 2) {
                throw new IllegalArgumentException("Группа должна содержать хотя бы два вызова.");
            }
            var ids = new HashSet<String>();
            for (ToolCall call : calls) {
                if (!ids.add(call.id())) {
                    throw new IllegalArgumentException("В группе повторяется идентификатор вызова.");
                }
            }
        }
    }

    record ToolResult(String callId, boolean successful, String text) implements Message {}
}
