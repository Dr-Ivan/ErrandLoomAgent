package com.errandloom.agent.tasks;

import com.errandloom.agent.memory.PostgresMemory;
import com.errandloom.agent.storage.AgentDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "ERRANDLOOM_QUEUE_TEST", matches = "1")
class TaskStoreIntegrationTest {
    @TempDir
    Path workspace;

    @Test
    void isolatesWorkspacesAndPreventsTwoWorkersFromClaimingInOneWorkspace() throws Exception {
        var db = AgentDatabase.fromEnvironment();
        String scope = workspace.toRealPath().toString();
        var memory = new PostgresMemory(db);
        var store = new TaskStore(db, scope);
        var other = new TaskStore(db, scope + "-other");
        var session = memory.openSession(scope, null);
        var first = store.submit(session, "Первое");
        var second = store.submit(session, "Второе");
        assertTrue(other.find(first.id()).isEmpty());
        assertThrows(IOException.class, () -> other.submit(session, "Чужая задача"));
        try (var worker = store.openWorker()) {
            assertThrows(IOException.class, store::openWorker);
            assertEquals(first.id(), worker.claim().orElseThrow().id());
            assertEquals(Task.Status.RUNNING, store.find(first.id()).orElseThrow().status());
            worker.fail(first.id(), "Пробная ошибка");
            assertEquals(second.id(), worker.claim().orElseThrow().id());
        }
        try (var worker = store.openWorker()) {
            worker.failInterrupted();
            assertTrue(worker.claim().isEmpty());
        }
        assertEquals(Task.Status.FAILED, store.find(second.id()).orElseThrow().status());
        assertTrue(store.find(second.id()).orElseThrow().outcome().contains("остановился"));
    }

    @Test
    void savesTaskResultAndConversationTurnAtomically() throws Exception {
        var db = AgentDatabase.fromEnvironment();
        String scope = workspace.toRealPath().toString();
        var memory = new PostgresMemory(db);
        var store = new TaskStore(db, scope);
        var session = memory.openSession(scope, null);
        var task = store.submit(session, "Тестовый ход");
        try (var worker = store.openWorker()) {
            assertEquals(task.id(), worker.claim().orElseThrow().id());
            try (var turn = memory.beginTurn(scope, session)) {
                assertThrows(IOException.class, () -> turn.save(task.request(), "Новый ответ", turn.snapshot().summary(),
                        (connection, answer) -> {
                            store.succeed(connection, task.id(), answer);
                            throw new SQLException("Ошибка после записи результата");
                        }));
            }
            assertEquals(Task.Status.RUNNING, store.find(task.id()).orElseThrow().status());
            try (var turn = memory.beginTurn(scope, session)) {
                assertEquals(0, turn.snapshot().lastTurn());
                turn.save(task.request(), "Ответ", turn.snapshot().summary(),
                        (connection, answer) -> store.succeed(connection, task.id(), answer));
            }
            try (var turn = memory.beginTurn(scope, session)) {
                assertEquals(1, turn.snapshot().lastTurn());
            }
        }
        var result = store.find(task.id()).orElseThrow();
        assertEquals(Task.Status.SUCCEEDED, result.status());
        assertEquals("Ответ", result.outcome());
    }
}
