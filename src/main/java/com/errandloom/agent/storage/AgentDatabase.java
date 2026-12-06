package com.errandloom.agent.storage;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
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

    private static IllegalStateException invalidPort() {
        return new IllegalStateException("ERRANDLOOM_DB_PORT должен быть номером порта.");
    }
}
