package com.errandloom.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.errandloom.agent.tools.files.ListDirectoryTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentLoopTest {
    @TempDir
    Path workspace;

    @Test
    void passesRealDirectoryEntriesBackToModelWithCallId() throws IOException {
        Files.writeString(workspace.resolve("beta.txt"), "private content");
        Files.writeString(workspace.resolve("alpha.txt"), "private content");
        var user = new Message.User("Покажи файлы");
        var call = new Message.ToolCall("call-1", "list_directory", Map.of());
        var tool = new ListDirectoryTool(workspace);
        ModelGateway gateway = (history, tools) -> {
            assertEquals(List.of(tool.definition()), tools);
            if (history.size() == 1) {
                assertEquals(List.of(user), history);
                return call;
            }
            assertEquals(List.of(user, call, new Message.ToolResult("call-1", true, "alpha.txt\nbeta.txt")), history);
            return new Message.Answer("Оба файла найдены.");
        };

        assertEquals("Оба файла найдены.", new AgentLoop(gateway, List.of(tool), 1).run(user.text()));
    }

    @Test
    void returnsDirectAnswerWithoutAToolCall() throws IOException {
        ModelGateway gateway = (history, tools) -> new Message.Answer("Готово");
        assertEquals("Готово", new AgentLoop(gateway, List.of(), 0).run("Ответь коротко"));
    }

    @Test
    void rejectsPathFromModelBeforeListingFiles() throws IOException {
        Files.writeString(workspace.resolve("alpha.txt"), "private content");
        var call = new Message.ToolCall("call-2", "list_directory", Map.of("path", ".."));
        var error = new Message.ToolResult("call-2", false, "Инструмент получил недопустимые аргументы.");

        var agent = new AgentLoop(repliesWithCallThenChecksResult(call, error),
                List.of(new ListDirectoryTool(workspace)), 1);

        assertEquals("Вызов отклонён.", agent.run("Покажи файлы"));
    }

    @Test
    void reportsUnknownToolToModel() throws IOException {
        var call = new Message.ToolCall("call-3", "unknown_tool", Map.of());
        var error = new Message.ToolResult("call-3", false, "Неизвестный инструмент.");
        var agent = new AgentLoop(repliesWithCallThenChecksResult(call, error),
                List.of(new ListDirectoryTool(workspace)), 1);

        assertEquals("Вызов отклонён.", agent.run("Покажи файлы"));
    }

    @Test
    void stopsBeforeExecutingToolBeyondLimit() {
        var executions = new AtomicInteger();
        ModelGateway gateway = (history, tools) -> new Message.ToolCall("call-" + history.size(), "count", Map.of());
        var agent = new AgentLoop(gateway, List.of(countingTool(executions)), 1);

        assertThrows(IllegalStateException.class, () -> agent.run("Вызови инструмент"));
        assertEquals(1, executions.get());
    }

    @Test
    void stopsBeforeExecutingAnyCallOfABatchThatExceedsTheRemainingLimit() {
        var executions = new AtomicInteger();
        var firstCall = new Message.ToolCall("call-1", "count", Map.of());
        var batch = new Message.ToolCalls(List.of(
                new Message.ToolCall("call-2", "count", Map.of()),
                new Message.ToolCall("call-3", "count", Map.of())));
        ModelGateway gateway = (history, tools) -> history.size() == 1 ? firstCall : batch;
        var agent = new AgentLoop(gateway, List.of(countingTool(executions)), 2);

        var error = assertThrows(IllegalStateException.class, () -> agent.run("Вызови инструмент"));
        assertEquals("Достигнут лимит вызовов инструментов.", error.getMessage());
        assertEquals(1, executions.get());
    }

    private static Tool countingTool(AtomicInteger executions) {
        return new Tool() {
            @Override
            public Definition definition() {
                return new Definition("count", "Сосчитать вызов.");
            }

            @Override
            public String execute(Map<String, String> arguments) {
                return Integer.toString(executions.incrementAndGet());
            }
        };
    }

    private static ModelGateway repliesWithCallThenChecksResult(Message.ToolCall call, Message.ToolResult expected) {
        return (history, tools) -> {
            if (history.size() == 1) {
                return call;
            }
            assertEquals(call, history.get(history.size() - 2));
            assertEquals(expected, history.getLast());
            return new Message.Answer("Вызов отклонён.");
        };
    }
}
