package com.errandloom.agent.tasks;

import com.errandloom.agent.conversation.ConversationRunner;
import com.errandloom.agent.core.Tool;
import com.errandloom.agent.observability.AgentTelemetry;
import io.opentelemetry.api.trace.SpanKind;

import java.io.IOException;

public final class TaskWorker {
    private final TaskStore store;
    private final ConversationRunner runner;
    private final AgentTelemetry telemetry;

    public TaskWorker(TaskStore store, ConversationRunner runner, AgentTelemetry telemetry) {
        this.store = store;
        this.runner = runner;
        this.telemetry = telemetry;
    }

    public void run() throws IOException {
        try (var worker = store.openWorker()) {
            worker.failInterrupted();
            System.out.println("Воркер запущен. Для выхода нажми Ctrl+C.");
            while (!Thread.currentThread().isInterrupted()) {
                var next = worker.claim();
                if (next.isEmpty()) {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    execute(worker, next.get());
                }
            }
        }
    }

    private void execute(TaskStore.Worker worker, Task task) throws IOException {
        try (var operation = telemetry.start("task.execute", SpanKind.INTERNAL)) {
            operation.attribute("task_id", task.id().toString());
            operation.attribute("session_id", task.sessionId().toString());
            try {
                runner.run(task.sessionId(), task.request(), (connection, answer) -> store.succeed(connection, task.id(), answer));
                operation.success();
            } catch (IOException | IllegalArgumentException | IllegalStateException exception) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                operation.attribute("error_type", exception.getClass().getSimpleName());
                String reason = exception instanceof Tool.Rejected
                        ? exception.getMessage() : "Поручение завершилось ошибкой. Проверь настройки воркера и трассу задачи.";
                worker.fail(task.id(), reason);
            }
        }
    }
}
