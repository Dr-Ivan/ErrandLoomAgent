package com.errandloom.agent.tasks;

import com.errandloom.agent.storage.AgentDatabase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class TaskStore {
    private static final String INTERRUPTED = "Воркер остановился во время выполнения. Поручение можно отправить заново.";
    private final AgentDatabase database;
    private final String workspace;

    public TaskStore(AgentDatabase database, String workspace) {
        this.database = database;
        this.workspace = workspace;
    }

    public Task submit(UUID session, String request) throws IOException {
        try (var connection = database.connect()) {
            return submit(connection, session, request, null);
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    public Task submit(Connection connection, UUID session, String request, TelegramAddress replyTo)
            throws IOException, SQLException {
        checkRequest(request);
        UUID id = UUID.randomUUID();
        try (var statement = connection.prepareStatement("""
                INSERT INTO agent_tasks.tasks (id, session_id, request_text, telegram_bot_id, telegram_chat_id)
                SELECT ?, s.id, ?, ?, ? FROM agent_memory.sessions AS s WHERE s.id = ? AND s.workspace = ?
                """)) {
            statement.setObject(1, id);
            statement.setString(2, request);
            if (replyTo == null) {
                statement.setNull(3, Types.BIGINT);
                statement.setNull(4, Types.BIGINT);
            } else {
                statement.setLong(3, replyTo.botId());
                statement.setLong(4, replyTo.chatId());
            }
            statement.setObject(5, session);
            statement.setString(6, workspace);
            if (statement.executeUpdate() != 1) {
                throw new IOException("Сессия не найдена в этой рабочей папке.");
            }
        }
        return new Task(id, session, request, Task.Status.QUEUED, null);
    }

    public Optional<Task> find(UUID id) throws IOException {
        try (var connection = database.connect()) {
            return find(connection, id);
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    public Optional<Task> find(Connection connection, UUID id) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT t.id, t.session_id, t.request_text, t.status, t.outcome
                FROM agent_tasks.tasks t JOIN agent_memory.sessions s ON s.id = t.session_id
                WHERE s.workspace = ? AND t.id = ?
                """)) {
            statement.setString(1, workspace);
            statement.setObject(2, id);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    public List<Task> recent(UUID session) throws IOException {
        try (var connection = database.connect();
             var statement = connection.prepareStatement("""
                     SELECT t.id, t.session_id, t.request_text, t.status, t.outcome
                     FROM agent_tasks.tasks t JOIN agent_memory.sessions s ON s.id = t.session_id
                     WHERE s.workspace = ? AND t.session_id = ?
                     ORDER BY t.created_at DESC, t.id LIMIT 15
                     """)) {
            statement.setString(1, workspace);
            statement.setObject(2, session);
            var result = new ArrayList<Task>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(read(rows));
                }
            }
            return result;
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    public Worker openWorker() throws IOException {
        try {
            // The two-integer advisory lock is separate from the locks on individual sessions.
            var connection = database.tryLock(1163021389, workspace)
                    .orElseThrow(() -> new IOException("Воркер для этой рабочей папки уже запущен."));
            return new Worker(connection);
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    public void succeed(Connection connection, UUID id, String answer) throws SQLException {
        finish(connection, id, Task.Status.SUCCEEDED, answer);
    }

    private void finish(Connection connection, UUID id, Task.Status status, String outcome) throws SQLException {
        try (var statement = connection.prepareStatement("""
                UPDATE agent_tasks.tasks t SET status = ?, outcome = ?, finished_at = clock_timestamp()
                FROM agent_memory.sessions s
                WHERE t.session_id = s.id AND s.workspace = ? AND t.id = ? AND t.status = 'running'
                RETURNING t.id, t.session_id, t.request_text, t.status, t.outcome, t.telegram_bot_id, t.telegram_chat_id
                """)) {
            statement.setString(1, status.value());
            statement.setString(2, outcome);
            statement.setString(3, workspace);
            statement.setObject(4, id);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Task no longer running");
                }
                queueResult(connection, rows);
            }
        }
    }

    private void queueResult(Connection connection, ResultSet row) throws SQLException {
        Long bot = row.getObject("telegram_bot_id", Long.class);
        if (bot != null) {
            enqueueMessage(connection, new TelegramAddress(bot, row.getLong("telegram_chat_id")), read(row).describe());
        }
    }

    public void enqueueMessage(Connection connection, TelegramAddress address, String text) throws SQLException {
        String body = clean(text);
        if (body.length() > 3500) {
            int cut = 3500;
            if (Character.isHighSurrogate(body.charAt(cut - 1))) {
                cut--;
            }
            body = body.substring(0, cut) + "\nПолный результат доступен в CLI.";
        }
        try (var statement = connection.prepareStatement("""
                INSERT INTO agent_tasks.telegram_outbox (bot_id, chat_id, workspace, body) VALUES (?, ?, ?, ?)
                """)) {
            statement.setLong(1, address.botId());
            statement.setLong(2, address.chatId());
            statement.setString(3, workspace);
            statement.setString(4, body);
            statement.executeUpdate();
        }
    }

    public static String clean(String text) {
        return text.replaceAll("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]", "?");
    }

    private static void checkRequest(String request) {
        if (request.isBlank() || request.indexOf('\0') >= 0
                || request.getBytes(StandardCharsets.UTF_8).length > 8192) {
            throw new IllegalArgumentException("Поручение должно содержать от 1 до 8192 байт текста.");
        }
    }

    private static Task read(ResultSet row) throws SQLException {
        return new Task(row.getObject("id", UUID.class), row.getObject("session_id", UUID.class),
                row.getString("request_text"), Task.Status.parse(row.getString("status")), row.getString("outcome"));
    }

    private static IOException databaseError() {
        return new IOException("Не удалось обратиться к очереди. Проверь PostgreSQL и инициализацию схемы.");
    }

    public record TelegramAddress(long botId, long chatId) {}

    public final class Worker implements AutoCloseable {
        private final Connection lockConnection;

        private Worker(Connection lockConnection) {
            this.lockConnection = lockConnection;
        }

        public void failInterrupted() throws IOException {
            try {
                database.transaction(connection -> {
                    try (var statement = connection.prepareStatement("""
                            UPDATE agent_tasks.tasks t
                            SET status = 'failed', outcome = ?, finished_at = clock_timestamp()
                            FROM agent_memory.sessions s
                            WHERE s.id = t.session_id AND s.workspace = ? AND t.status = 'running'
                            RETURNING t.id, t.session_id, t.request_text, t.status, t.outcome, t.telegram_bot_id, t.telegram_chat_id
                            """)) {
                        statement.setString(1, INTERRUPTED);
                        statement.setString(2, workspace);
                        try (var rows = statement.executeQuery()) {
                            while (rows.next()) {
                                queueResult(connection, rows);
                            }
                        }
                    }
                    return null;
                });
            } catch (SQLException exception) {
                throw databaseError();
            }
        }

        public Optional<Task> claim() throws IOException {
            try (var statement = lockConnection.prepareStatement("""
                    WITH next_task AS (
                        SELECT t.id FROM agent_tasks.tasks t JOIN agent_memory.sessions s ON s.id = t.session_id
                        WHERE s.workspace = ? AND t.status = 'queued'
                        ORDER BY t.created_at, t.id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                    )
                    UPDATE agent_tasks.tasks t SET status = 'running', started_at = clock_timestamp()
                    FROM next_task WHERE next_task.id = t.id
                    RETURNING t.id, t.session_id, t.request_text, t.status, t.outcome
                    """)) {
                statement.setString(1, workspace);
                try (var rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(read(rows)) : Optional.empty();
                }
            } catch (SQLException exception) {
                throw databaseError();
            }
        }

        public void fail(UUID id, String reason) throws IOException {
            try {
                database.transaction(connection -> {
                    finish(connection, id, Task.Status.FAILED, reason);
                    return null;
                });
            } catch (SQLException exception) {
                throw databaseError();
            }
        }

        @Override
        public void close() throws IOException {
            try {
                lockConnection.close();
            } catch (SQLException exception) {
                throw databaseError();
            }
        }
    }
}
