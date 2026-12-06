package com.errandloom.agent.storage;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Optional;
import java.util.Properties;

public final class AgentDatabase {
    private final String url;
    private final Properties properties = new Properties();

    public AgentDatabase(int port, String password) {
        url = "jdbc:postgresql://127.0.0.1:" + port + "/errandloom";
        properties.setProperty("user", "errandloom_app");
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("socketTimeout", "10");
        properties.setProperty("tcpKeepAlive", "true");
    }

    public static AgentDatabase fromEnvironment() {
        String password = System.getenv("ERRANDLOOM_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Укажи ERRANDLOOM_DB_PASSWORD для подключения к PostgreSQL.");
        }
        String configured = System.getenv("ERRANDLOOM_DB_PORT");
        int port = 55_432;
        if (configured != null && !configured.isBlank()) {
            try {
                port = Integer.parseInt(configured);
            } catch (NumberFormatException exception) {
                throw invalidPort();
            }
        }
        if (port < 1 || port > 65_535) {
            throw invalidPort();
        }
        return new AgentDatabase(port, password);
    }

    public Connection connect() throws SQLException {
        return DriverManager.getConnection(url, properties);
    }

    public Optional<Connection> tryLock(int namespace, String key) throws SQLException {
        var connection = connect();
        try {
            try (var statement = connection.prepareStatement("SELECT pg_try_advisory_lock(?, hashtext(?))")) {
                statement.setInt(1, namespace);
                statement.setString(2, key);
                try (var rows = statement.executeQuery()) {
                    if (rows.next() && rows.getBoolean(1)) {
                        return Optional.of(connection);
                    }
                }
            }
        } catch (SQLException | RuntimeException exception) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            throw exception;
        }
        connection.close();
        return Optional.empty();
    }

    public <T> T transaction(Transaction<T> work) throws IOException, SQLException {
        try (var connection = connect()) {
            connection.setAutoCommit(false);
            try {
                T value = work.run(connection);
                connection.commit();
                return value;
            } catch (IOException | SQLException | RuntimeException exception) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    exception.addSuppressed(rollbackFailure);
                }
                throw exception;
            }
        }
    }

    @FunctionalInterface
    public interface Transaction<T> {
        T run(Connection connection) throws IOException, SQLException;
    }

    private static IllegalStateException invalidPort() {
        return new IllegalStateException("ERRANDLOOM_DB_PORT должен быть номером порта.");
    }
}
