package com.errandloom.agent.telegram;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.memory.PostgresMemory;
import com.errandloom.agent.storage.AgentDatabase;
import com.errandloom.agent.tasks.Task;
import com.errandloom.agent.tasks.TaskStore;
import com.errandloom.agent.tasks.TaskStore.TelegramAddress;
import com.errandloom.agent.tools.assist.ToolInput;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

final class TelegramStore {
    private static final String HELP = """
            Отправь поручение обычным сообщением.
            /new — начать диалог
            /resume <UUID> — открыть сессию
            /status <UUID> — посмотреть результат поручения
            /remember <факт> — добавить запись в общую память
            /forget <UUID> — удалить запись из общей памяти
            """;

    private final AgentDatabase database;
    private final TaskStore tasks;
    private final String workspace;
    private final TelegramAddress recipient;

    TelegramStore(AgentDatabase database, String workspace, TelegramAddress recipient) {
        this.database = database;
        this.tasks = new TaskStore(database, workspace);
        this.workspace = workspace;
        this.recipient = recipient;
    }

    Connection openPolling() throws IOException {
        try {
            return database.tryLock(1163021390, Long.toString(recipient.botId()))
                    .orElseThrow(() -> new IOException("Для этого бота уже запущен процесс Telegram."));
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    void accept(long updateId, String text) throws IOException {
        try {
            database.transaction(connection -> {
                if (recordUpdate(connection, updateId)) {
                    String reply;
                    try {
                        reply = handle(connection, text);
                    } catch (PostgresMemory.SessionNotFound | Tool.Rejected | IllegalArgumentException exception) {
                        reply = exception.getMessage();
                    }
                    tasks.enqueueMessage(connection, recipient, reply);
                }
                return null;
            });
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    private boolean recordUpdate(Connection connection, long updateId) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO agent_tasks.telegram_updates (bot_id, update_id) VALUES (?, ?) ON CONFLICT DO NOTHING
                """)) {
            statement.setLong(1, recipient.botId());
            statement.setLong(2, updateId);
            return statement.executeUpdate() == 1;
        }
    }

    private String handle(Connection connection, String text) throws IOException, SQLException {
        String[] parts = text.strip().split("\\s+", 2);
        String parameter = parts.length == 2 ? parts[1] : "";
        return switch (parts[0]) {
            case "/start", "/help" -> "Сессия: " + currentSession(connection) + "\n" + HELP;
            case "/new" -> "Сессия: " + switchSession(connection, null);
            case "/resume" -> "Сессия: " + switchSession(connection, ToolInput.uuid(parameter));
            case "/status" -> tasks.find(connection, ToolInput.uuid(parameter)).map(Task::describe)
                    .orElse("Поручение не найдено в этой рабочей папке.");
            case "/remember", "/forget" -> submit(connection, text);
            default -> parts[0].startsWith("/") ? HELP : submit(connection, text);
        };
    }

    private String submit(Connection connection, String text) throws IOException, SQLException {
        return tasks.submit(connection, currentSession(connection), text, recipient).describe();
    }

    private UUID currentSession(Connection connection) throws SQLException, PostgresMemory.SessionNotFound {
        try (var statement = connection.prepareStatement("""
                SELECT b.session_id FROM agent_tasks.telegram_sessions b
                JOIN agent_memory.sessions s ON s.id = b.session_id AND s.workspace = b.workspace
                WHERE b.bot_id = ? AND b.chat_id = ? AND b.workspace = ?
                """)) {
            scope(statement, 1);
            try (var rows = statement.executeQuery()) {
                if (rows.next()) {
                    return rows.getObject("session_id", UUID.class);
                }
            }
        }
        return switchSession(connection, null);
    }

    private UUID switchSession(Connection connection, UUID requested) throws SQLException, PostgresMemory.SessionNotFound {
        UUID id = PostgresMemory.openSession(connection, workspace, requested);
        try (var statement = connection.prepareStatement("""
                INSERT INTO agent_tasks.telegram_sessions (bot_id, chat_id, workspace, session_id)
                VALUES (?, ?, ?, ?) ON CONFLICT (bot_id, chat_id, workspace)
                DO UPDATE SET session_id = EXCLUDED.session_id
                """)) {
            scope(statement, 1);
            statement.setObject(4, id);
            statement.executeUpdate();
        }
        return id;
    }

    Optional<Outgoing> pending() throws IOException {
        try (var connection = database.connect();
             var statement = connection.prepareStatement("""
                     SELECT id, body, next_attempt_at <= clock_timestamp() AS ready
                     FROM agent_tasks.telegram_outbox
                     WHERE bot_id = ? AND chat_id = ? AND workspace = ? ORDER BY id LIMIT 1
                     """)) {
            scope(statement, 1);
            try (var rows = statement.executeQuery()) {
                return rows.next() && rows.getBoolean("ready")
                        ? Optional.of(new Outgoing(rows.getLong("id"), rows.getString("body"))) : Optional.empty();
            }
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    void remove(long id) throws IOException {
        try (var connection = database.connect();
             var statement = connection.prepareStatement("""
                     DELETE FROM agent_tasks.telegram_outbox WHERE bot_id = ? AND chat_id = ? AND workspace = ? AND id = ?
                     """)) {
            scope(statement, 1);
            statement.setLong(4, id);
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    void postpone(long id, int seconds) throws IOException {
        try (var connection = database.connect();
             var statement = connection.prepareStatement("""
                     UPDATE agent_tasks.telegram_outbox
                     SET next_attempt_at = clock_timestamp() + (? * INTERVAL '1 second')
                     WHERE bot_id = ? AND chat_id = ? AND workspace = ? AND id = ?
                     """)) {
            statement.setInt(1, seconds);
            scope(statement, 2);
            statement.setLong(5, id);
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    private void scope(PreparedStatement statement, int first) throws SQLException {
        statement.setLong(first, recipient.botId());
        statement.setLong(first + 1, recipient.chatId());
        statement.setString(first + 2, workspace);
    }

    private static IOException databaseError() {
        return new IOException("Не удалось сохранить состояние Telegram. Проверь PostgreSQL и инициализацию схемы.");
    }

    record Outgoing(long id, String body) {}
}
