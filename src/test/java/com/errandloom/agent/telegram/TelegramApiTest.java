package com.errandloom.agent.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TelegramApiTest {
    private static final String TOKEN = "1234:telegram-fixture";
    private static final JsonMapper JSON = new JsonMapper();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void sendsPollingRequestWithOffsetToBotApiPath() throws IOException {
        var request = new AtomicReference<JsonNode>();
        respond("getUpdates", 200, """
                {"ok":true,"result":[{"update_id":42}]}
                """, request);
        try (var api = newApi()) {
            assertEquals(42, api.updates(41L).get(0).path("update_id").longValue());
        }
        assertEquals(41, request.get().path("offset").longValue());
        assertEquals("message", request.get().path("allowed_updates").get(0).textValue());
        assertTrue(request.get().path("timeout").intValue() > 0);
    }

    @Test
    void preservesRetryAfterAndHidesRemoteErrorBody() {
        var request = new AtomicReference<JsonNode>();
        respond("sendMessage", 429, """
                {"ok":false,"error_code":429,"description":"%s","parameters":{"retry_after":17}}
                """.formatted(TOKEN), request);
        try (var api = newApi()) {
            var failure = assertThrows(TelegramApi.Failure.class, () -> api.sendMessage(123L, "Поручение готово"));
            assertEquals(429, failure.code());
            assertEquals(17, failure.retryAfter());
            assertFalse(failure.getMessage().contains(TOKEN));
        }
        assertEquals(123, request.get().path("chat_id").longValue());
        assertEquals("Поручение готово", request.get().path("text").textValue());
        assertTrue(request.get().at("/link_preview_options/is_disabled").booleanValue());
        assertFalse(request.get().has("parse_mode"));
    }

    private TelegramApi newApi() {
        return new TelegramApi(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"), TOKEN);
    }

    private void respond(String method, int status, String body, AtomicReference<JsonNode> request) {
        server.createContext("/bot" + TOKEN + "/" + method, exchange -> {
            try (exchange) {
                request.set(JSON.readTree(exchange.getRequestBody()));
                byte[] response = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
            }
        });
    }
}
