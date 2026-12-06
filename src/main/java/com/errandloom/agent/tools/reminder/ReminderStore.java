package com.errandloom.agent.tools.reminder;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.storage.AgentDatabase;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

final class ReminderStore {
    private final AgentDatabase database;
    private final String workspace;

    ReminderStore(AgentDatabase database, String workspace) {
        this.database = database;
        this.workspace = workspace;
    }

    Reminder insert(Reminder reminder) throws IOException {
        try (var connection = database.connect();
             var statement = connection.prepareStatement("""
                     INSERT INTO agent_reminders.reminders (id, workspace, message, due_at, repeat, local_time, zone_id)
                     VALUES (?, ?, ?, ?, ?, ?, ?)
                     """)) {
            statement.setObject(1, reminder.id());
            statement.setString(2, workspace);
            statement.setString(3, reminder.message());
            statement.setObject(4, reminder.due().atOffset(ZoneOffset.UTC));
            statement.setString(5, reminder.repeat().setting());
            statement.setObject(6, reminder.localTime());
            statement.setString(7, reminder.zone().getId());
            statement.executeUpdate();
            return reminder;
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    List<Reminder> list(int limit) throws IOException {
        try (var connection = database.connect();
             var statement = connection.prepareStatement("""
                     SELECT id, message, due_at, repeat, local_time, zone_id
                     FROM agent_reminders.reminders WHERE workspace = ?
                     ORDER BY due_at, id LIMIT ?
                     """)) {
            statement.setString(1, workspace);
            statement.setInt(2, limit);
            var reminders = new ArrayList<Reminder>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    reminders.add(read(rows));
                }
            }
            return reminders;
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    Optional<Reminder> find(UUID id) throws IOException {
        try (var connection = database.connect();
             var statement = connection.prepareStatement("""
                     SELECT id, message, due_at, repeat, local_time, zone_id
                     FROM agent_reminders.reminders WHERE workspace = ? AND id = ?
                     """)) {
            statement.setString(1, workspace);
            statement.setObject(2, id);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    boolean cancel(UUID id) throws IOException {
        try (var connection = database.connect()) {
            return delete(connection, id);
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    boolean deliverNext(Instant now, Delivery delivery) throws IOException {
        try (var connection = database.connect()) {
            connection.setAutoCommit(false);
            var reminder = lockNext(connection, now);
            if (reminder.isEmpty()) {
                connection.commit();
                return false;
            }
            Reminder current = reminder.get();
            delivery.show(current);
            if (current.repeat() == Reminder.Repeat.ONCE) {
                delete(connection, current.id());
            } else {
                try (var update = connection.prepareStatement("""
                        UPDATE agent_reminders.reminders SET due_at = ? WHERE workspace = ? AND id = ?
                        """)) {
                    update.setObject(1, current.nextAfter(now).atOffset(ZoneOffset.UTC));
                    update.setString(2, workspace);
                    update.setObject(3, current.id());
                    update.executeUpdate();
                }
            }
            connection.commit();
            return true;
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    private Optional<Reminder> lockNext(Connection connection, Instant now) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT id, message, due_at, repeat, local_time, zone_id
                FROM agent_reminders.reminders WHERE workspace = ? AND due_at <= ?
                ORDER BY due_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                """)) {
            statement.setString(1, workspace);
            statement.setObject(2, now.atOffset(ZoneOffset.UTC));
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    private boolean delete(Connection connection, UUID id) throws SQLException {
        try (var statement = connection.prepareStatement(
                "DELETE FROM agent_reminders.reminders WHERE workspace = ? AND id = ?")) {
            statement.setString(1, workspace);
            statement.setObject(2, id);
            return statement.executeUpdate() == 1;
        }
    }

    private static Reminder read(ResultSet row) throws SQLException {
        return new Reminder(row.getObject("id", UUID.class), row.getString("message"),
                row.getObject("due_at", OffsetDateTime.class).toInstant(),
                Reminder.Repeat.parse(row.getString("repeat")), row.getObject("local_time", LocalTime.class),
                ZoneId.of(row.getString("zone_id")));
    }

    private static Tool.Rejected databaseError() {
        return new Tool.Rejected("Не удалось обратиться к напоминаниям. Проверь PostgreSQL и инициализацию схемы.");
    }

    @FunctionalInterface
    interface Delivery {
        void show(Reminder reminder) throws IOException;
    }
}
