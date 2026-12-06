package com.errandloom.agent.memory;

import com.errandloom.agent.gateway.HttpModelGateway;
import com.errandloom.agent.storage.AgentDatabase;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.UUID;

public final class PostgresMemory {
    private static final String EMBEDDING_SPACE = "yandex-text-embeddings-v2-256";
    private static final int RECENT_TURNS = 24;
    private static final int SUMMARY_BATCH = 12;
    private static final int MAX_MATCHES = 3;
    private static final int LISTED_SESSIONS = 30;
    private static final double MIN_SIMILARITY = 0.30;
    private static final Comparator<Match> BY_SCORE = Comparator.comparingDouble(Match::score).thenComparing(Match::id);

    private final AgentDatabase database;

    public PostgresMemory(AgentDatabase database) {
        this.database = database;
    }

    public static PostgresMemory fromEnvironment() {
        return new PostgresMemory(AgentDatabase.fromEnvironment());
    }

    public UUID openSession(String workspace, UUID requested) throws IOException {
        try (var connection = database.connect()) {
            return openSession(connection, workspace, requested);
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    public static UUID openSession(Connection connection, String workspace, UUID requested)
            throws SQLException, SessionNotFound {
        if (requested != null) {
            try (var statement = connection.prepareStatement(
                    "SELECT 1 FROM agent_memory.sessions WHERE id = ? AND workspace = ?")) {
                statement.setObject(1, requested);
                statement.setString(2, workspace);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new SessionNotFound();
                    }
                }
            }
            return requested;
        }
        UUID id = UUID.randomUUID();
        try (var statement = connection.prepareStatement(
                "INSERT INTO agent_memory.sessions (id, workspace) VALUES (?, ?)")) {
            statement.setObject(1, id);
            statement.setString(2, workspace);
            statement.executeUpdate();
        }
        return id;
    }

    public SessionList listSessions(String workspace) throws IOException {
        try (var connection = database.connect();
             var statement = connection.prepareStatement("""
                     SELECT id, last_turn FROM agent_memory.sessions
                     WHERE workspace = ? ORDER BY last_turn DESC, id LIMIT ?
                     """)) {
            statement.setString(1, workspace);
            statement.setInt(2, LISTED_SESSIONS + 1);
            var sessions = new ArrayList<SessionInfo>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (sessions.size() == LISTED_SESSIONS) {
                        return new SessionList(List.copyOf(sessions), true);
                    }
                    sessions.add(new SessionInfo(rows.getObject(1, UUID.class), rows.getInt(2)));
                }
                return new SessionList(List.copyOf(sessions), false);
            }
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    public ActiveTurn beginTurn(String workspace, UUID sessionId) throws IOException {
        Connection connection;
        try {
            connection = database.connect();
        } catch (SQLException exception) {
            throw databaseError();
        }
        try {
            try (var lock = connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                lock.setLong(1, sessionId.getMostSignificantBits() ^ sessionId.getLeastSignificantBits());
                try (var rows = lock.executeQuery()) {
                    if (!rows.next() || !rows.getBoolean(1)) {
                        throw new IOException("В этой сессии уже выполняется поручение.");
                    }
                }
            }
            Snapshot snapshot = readSnapshot(connection, workspace, sessionId);
            return new ActiveTurn(connection, sessionId, workspace, snapshot);
        } catch (IOException | SQLException | RuntimeException exception) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // Closing the failed connection must not hide the original error.
            }
            if (exception instanceof IOException ioException) {
                throw ioException;
            }
            if (exception instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw databaseError();
        }
    }

    private static Snapshot readSnapshot(Connection connection, String workspace, UUID id)
            throws SQLException, IOException {
        try (var statement = connection.prepareStatement("""
                SELECT summary, summarized_through, last_turn FROM agent_memory.sessions
                WHERE id = ? AND workspace = ?
                """)) {
            statement.setObject(1, id);
            statement.setString(2, workspace);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw unknownSession();
                }
                var summary = new Summary(rows.getString(1), rows.getInt(2));
                int lastTurn = rows.getInt(3);
                List<Exchange> recent = readTurns(connection, id, Math.max(summary.through(), lastTurn - RECENT_TURNS),
                        lastTurn, RECENT_TURNS);
                List<Exchange> oldest = readTurns(connection, id, summary.through(), lastTurn - 2, SUMMARY_BATCH);
                return new Snapshot(summary, lastTurn, recent, oldest);
            }
        }
    }

    private static List<Exchange> readTurns(Connection connection, UUID id, int after, int through, int limit)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT turn_number, user_text, answer_text FROM agent_memory.turns
                WHERE session_id = ? AND turn_number > ? AND turn_number <= ?
                ORDER BY turn_number LIMIT ?
                """)) {
            statement.setObject(1, id);
            statement.setInt(2, after);
            statement.setInt(3, through);
            statement.setInt(4, limit);
            try (var rows = statement.executeQuery()) {
                var turns = new ArrayList<Exchange>();
                while (rows.next()) {
                    turns.add(new Exchange(rows.getInt(1), rows.getString(2), rows.getString(3)));
                }
                return List.copyOf(turns);
            }
        }
    }

    public UUID remember(String workspace, String text, float[] vector) throws IOException {
        return remember(workspace, text, vector, null);
    }

    public UUID remember(String workspace, String text, float[] vector, AfterWrite<UUID> afterWrite) throws IOException {
        UUID id = UUID.randomUUID();
        Float[] components = new Float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            components[i] = vector[i];
        }
        try {
            return database.transaction(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO agent_memory.entries (id, workspace, text, embedding_space, dimensions, embedding)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """)) {
                    var array = connection.createArrayOf("real", components);
                    try {
                        statement.setObject(1, id);
                        statement.setString(2, workspace);
                        statement.setString(3, text);
                        statement.setString(4, EMBEDDING_SPACE);
                        statement.setInt(5, vector.length);
                        statement.setArray(6, array);
                        statement.executeUpdate();
                    } finally {
                        array.free();
                    }
                }
                if (afterWrite != null) {
                    afterWrite.save(connection, id);
                }
                return id;
            });
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    public boolean forget(String workspace, UUID id) throws IOException {
        return forget(workspace, id, null);
    }

    public boolean forget(String workspace, UUID id, AfterWrite<Boolean> afterWrite) throws IOException {
        try {
            return database.transaction(connection -> {
                boolean removed;
                try (var statement = connection.prepareStatement(
                        "DELETE FROM agent_memory.entries WHERE workspace = ? AND id = ?")) {
                    statement.setString(1, workspace);
                    statement.setObject(2, id);
                    removed = statement.executeUpdate() == 1;
                }
                if (afterWrite != null) {
                    afterWrite.save(connection, removed);
                }
                return removed;
            });
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    boolean hasEntries(String workspace) throws IOException {
        try (var connection = database.connect(); var statement = connection.prepareStatement("""
                SELECT 1 FROM agent_memory.entries WHERE workspace = ? AND embedding_space = ? AND dimensions = ? LIMIT 1
                """)) {
            bindEmbeddingScope(statement, workspace);
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    Recall similar(String workspace, float[] query) throws IOException {
        try (var connection = database.connect(); var statement = connection.prepareStatement("""
                SELECT id, text, embedding FROM agent_memory.entries
                WHERE workspace = ? AND embedding_space = ? AND dimensions = ?
                """)) {
            connection.setAutoCommit(false);
            statement.setFetchSize(128);
            bindEmbeddingScope(statement, workspace);
            var best = new PriorityQueue<>(BY_SCORE);
            double queryNorm = norm(query);
            int candidates = 0;
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    candidates++;
                    var array = rows.getArray("embedding");
                    try {
                        double score = similarity(query, queryNorm, (Object[]) array.getArray());
                        if (score >= MIN_SIMILARITY) {
                            best.offer(new Match(rows.getObject("id", UUID.class), rows.getString("text"), score));
                            if (best.size() > MAX_MATCHES) {
                                best.poll();
                            }
                        }
                    } finally {
                        array.free();
                    }
                }
            }
            connection.commit();
            List<String> notes = best.stream().sorted(BY_SCORE.reversed()).map(Match::text).toList();
            return new Recall(candidates, notes);
        } catch (SQLException exception) {
            throw databaseError();
        }
    }

    private static void bindEmbeddingScope(java.sql.PreparedStatement statement, String workspace) throws SQLException {
        statement.setString(1, workspace);
        statement.setString(2, EMBEDDING_SPACE);
        statement.setInt(3, HttpModelGateway.EMBEDDING_DIMENSIONS);
    }

    private static double norm(float[] vector) {
        double squared = 0;
        for (float value : vector) {
            squared += (double) value * value;
        }
        return Math.sqrt(squared);
    }

    private static double similarity(float[] query, double queryNorm, Object[] stored) {
        if (stored.length != query.length || queryNorm == 0) {
            return Double.NEGATIVE_INFINITY;
        }
        double dot = 0;
        double squared = 0;
        for (int i = 0; i < query.length; i++) {
            if (!(stored[i] instanceof Number component) || !Double.isFinite(component.doubleValue())) {
                return Double.NEGATIVE_INFINITY;
            }
            double value = component.doubleValue();
            dot += query[i] * value;
            squared += value * value;
        }
        return squared == 0 ? Double.NEGATIVE_INFINITY : dot / (queryNorm * Math.sqrt(squared));
    }

    private static IOException databaseError() {
        return new IOException("Не удалось выполнить операцию с памятью PostgreSQL. Проверь стек памяти и его пароль.");
    }

    private static SessionNotFound unknownSession() {
        return new SessionNotFound();
    }

    public static final class SessionNotFound extends IOException {
        public SessionNotFound() {
            super("Сессия не найдена в этой рабочей папке.");
        }
    }

    @FunctionalInterface
    public interface AfterWrite<T> {
        void save(Connection connection, T result) throws SQLException;
    }

    public record SessionInfo(UUID id, int turns) {}
    public record SessionList(List<SessionInfo> sessions, boolean hasMore) {}
    public record Summary(String text, int through) {}
    record Exchange(int number, String user, String answer) {}
    public record Snapshot(Summary summary, int lastTurn, List<Exchange> recent, List<Exchange> oldest) {}
    record Recall(int candidates, List<String> notes) {}
    private record Match(UUID id, String text, double score) {}

    public static final class ActiveTurn implements AutoCloseable {
        private final Connection connection;
        private final UUID sessionId;
        private final String workspace;
        private final Snapshot snapshot;

        private ActiveTurn(Connection connection, UUID sessionId, String workspace, Snapshot snapshot) {
            this.connection = connection;
            this.sessionId = sessionId;
            this.workspace = workspace;
            this.snapshot = snapshot;
        }

        public Snapshot snapshot() {
            return snapshot;
        }

        public void save(String user, String answer, Summary summary) throws IOException {
            save(user, answer, summary, null);
        }

        public void save(String user, String answer, Summary summary, AfterWrite<String> afterWrite) throws IOException {
            try {
                connection.setAutoCommit(false);
                int turn = snapshot.lastTurn() + 1;
                try (var update = connection.prepareStatement("""
                        UPDATE agent_memory.sessions SET last_turn = ?, summary = ?, summarized_through = ?
                        WHERE id = ? AND workspace = ? AND last_turn = ?
                        """); var insert = connection.prepareStatement("""
                        INSERT INTO agent_memory.turns (session_id, turn_number, user_text, answer_text) VALUES (?, ?, ?, ?)
                        """)) {
                    update.setInt(1, turn);
                    update.setString(2, summary.text());
                    update.setInt(3, summary.through());
                    update.setObject(4, sessionId);
                    update.setString(5, workspace);
                    update.setInt(6, snapshot.lastTurn());
                    if (update.executeUpdate() != 1) {
                        throw new SQLException("Conversation version changed");
                    }
                    insert.setObject(1, sessionId);
                    insert.setInt(2, turn);
                    insert.setString(3, user);
                    insert.setString(4, answer);
                    insert.executeUpdate();
                    if (afterWrite != null) {
                        afterWrite.save(connection, answer);
                    }
                    connection.commit();
                }
            } catch (SQLException exception) {
                try {
                    connection.rollback();
                } catch (SQLException ignored) {
                    // Closing this connection will also release the session lock.
                }
                throw databaseError();
            }
        }

        @Override
        public void close() throws IOException {
            try {
                connection.close();
            } catch (SQLException exception) {
                throw databaseError();
            }
        }
    }
}
