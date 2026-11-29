package com.errandloom.agent.tools.files;

import com.errandloom.agent.core.AgentLoop;
import com.errandloom.agent.core.Message;
import com.errandloom.agent.core.ModelGateway;
import com.errandloom.agent.core.Tool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class WorkspaceSessionTest {
    @TempDir
    Path workspace;

    @Test
    void usesTargetInstructionsBeforeAcceptingAnEditInTheSameBatch() throws IOException {
        Path notes = Files.createDirectory(workspace.resolve("notes"));
        Path unrelated = Files.createDirectory(workspace.resolve("unrelated"));
        Files.writeString(workspace.resolve("AGENTS.md"), "root-rule");
        Files.writeString(notes.resolve("AGENTS.md"), "notes-rule");
        Files.writeString(unrelated.resolve("AGENTS.md"), "unrelated-rule");
        Path target = Files.writeString(notes.resolve("sample.md"), "# Новый черновик\n");
        var approvals = new AtomicInteger();
        var session = new WorkspaceSession(workspace, preview -> {
            approvals.incrementAndGet();
            assertEquals("# Новый черновик", preview.oldText());
            assertEquals("# Готовая заметка", preview.newText());
            return true;
        }, null);
        var submittedEdit = Map.of("path", "notes/sample.md", "old_text", "# Новый черновик", "new_text", "# Готовая заметка");
        var requests = new AtomicInteger();

        ModelGateway gateway = (history, definitions) -> {
            assertInstanceOf(Message.SystemPolicy.class, history.getFirst());
            JsonNode context = context(history);
            return switch (requests.incrementAndGet()) {
                case 1 -> {
                    assertEquals("root-rule", context.at("/rules/0/text").textValue());
                    assertEquals(1, context.path("rules").size());
                    yield new Message.ToolCalls(List.of(
                            new Message.ToolCall("read", "read_file", Map.of("path", "notes/sample.md")),
                            new Message.ToolCall("early-edit", "edit_file", submittedEdit)));
                }
                case 2 -> {
                    assertEquals(2, context.path("rules").size());
                    assertEquals("notes", context.at("/rules/1/directory").textValue());
                    assertEquals(Path.of("notes", "AGENTS.md").toString(), context.at("/rules/1/source").textValue());
                    assertEquals("notes-rule", context.at("/rules/1/text").textValue());
                    var failed = assertInstanceOf(Message.ToolResult.class, history.getLast());
                    assertFalse(failed.successful());
                    assertEquals("early-edit", failed.callId());
                    assertEquals(0, approvals.get());
                    assertEquals("# Новый черновик\n", Files.readString(target));
                    yield new Message.ToolCall("approved-edit", "edit_file", submittedEdit);
                }
                case 3 -> {
                    assertEquals(new Message.ToolResult("approved-edit", true, "Правка применена."), history.getLast());
                    yield new Message.Answer("Готово.");
                }
                default -> throw new AssertionError("Лишний запрос");
            };
        };

        var agent = new AgentLoop(session.contextualize(gateway), session.tools(), 3);
        assertEquals("Готово.", agent.run("Прочитай и обнови заголовок."));
        assertEquals("# Готовая заметка\n", Files.readString(target));
        assertEquals(1, approvals.get());
    }

    @Test
    void publishesMetadataAndLoadsOnlyTheRequestedSkill() throws IOException {
        addSkill("rename-heading", """
                ---
                name: rename-heading
                description: >-
                  Переименовывает заголовки
                  в заметках.
                ---
                MARKER_FOR_RENAME
                """);
        addSkill("sort-notes", """
                ---
                name: sort-notes
                description: Сортировка заметок.
                ---
                MARKER_FOR_SORT
                """);
        addSkill("invalid-skill", """
                ---
                name: invalid-skill
                description: первое
                description: второе
                ---
                THIS_SKILL_HAS_DUPLICATE_FIELDS
                """);
        var session = new WorkspaceSession(workspace, ignored -> fail("Правка не запрошена"), null);

        ModelGateway gateway = (history, definitions) -> {
            JsonNode context = context(history);
            assertEquals(2, context.path("skills").size());
            assertEquals("Переименовывает заголовки в заметках.", context.at("/skills/0/description").textValue());
            assertFalse(context.toString().contains("MARKER_FOR_RENAME"));
            assertFalse(context.toString().contains("MARKER_FOR_SORT"));
            assertTrue(definitions.stream().anyMatch(definition -> definition.name().equals("load_skill")));
            if (history.getLast() instanceof Message.User) {
                return new Message.ToolCall("skill", "load_skill", Map.of("name", "rename-heading"));
            }
            var loaded = assertInstanceOf(Message.ToolResult.class, history.getLast());
            assertTrue(loaded.successful());
            assertTrue(loaded.text().contains("MARKER_FOR_RENAME"));
            assertFalse(loaded.text().contains("MARKER_FOR_SORT"));
            return new Message.Answer("Навык загружен.");
        };

        var agent = new AgentLoop(session.contextualize(gateway), session.tools(), 3);
        assertEquals("Навык загружен.", agent.run("Подбери навык для смены заголовка."));
        Tool activation = session.tools().stream()
                .filter(tool -> tool.definition().name().equals("load_skill"))
                .findFirst().orElseThrow();
        assertThrows(Tool.Rejected.class, () -> activation.execute(Map.of("name", "invalid-skill")));
    }

    @Test
    void bothDirectoryToolsUseTheSameVisibleNames() throws IOException {
        Files.createFile(workspace.resolve(".env"));
        Files.createFile(workspace.resolve(".env.example"));
        Files.createDirectory(workspace.resolve(".git"));
        Files.createFile(workspace.resolve("notes.txt"));

        assertEquals(".env.example\nnotes.txt", new ListDirectoryTool(workspace).execute(Map.of()));
        assertEquals("./\n  .env.example\n  notes.txt", new ListTreeTool(workspace).execute(Map.of()));
    }

    private static JsonNode context(List<Message> history) throws IOException {
        var message = assertInstanceOf(Message.WorkspaceContext.class, history.get(1));
        return new JsonMapper().readTree(message.json());
    }

    private void addSkill(String name, String source) throws IOException {
        Path folder = Files.createDirectories(workspace.resolve(".agents/skills").resolve(name));
        Files.writeString(folder.resolve("SKILL.md"), source);
    }
}
