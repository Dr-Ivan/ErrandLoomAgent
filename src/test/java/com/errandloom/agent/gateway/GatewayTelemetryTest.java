package com.errandloom.agent.gateway;

import com.errandloom.agent.core.AgentLoop;
import com.errandloom.agent.observability.AgentTelemetry;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GatewayTelemetryTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String REQUEST_ID = "99730a83-775e-44a7-a7fe-676a5395fefe";
    private static final String BASE_REPLY = """
            {"choices":[{"message":{"role":"assistant","content":"fixture-answer"},"finish_reason":"stop"}]%s}
            """;

    private final AtomicReference<String> traceparent = new AtomicReference<>();
    private final List<String> logs = new ArrayList<>();
    private HttpServer server;
    private URI endpoint;
    private volatile String reply = BASE_REPLY.formatted("");
    private volatile int status = 200;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/llm", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                traceparent.set(exchange.getRequestHeaders().getFirst("traceparent"));
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("x-litellm-call-id", REQUEST_ID);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/llm");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void recordsUsageAndPropagatesTraceWithoutLoggingPromptOrAnswer() throws IOException {
        reply = BASE_REPLY.formatted(",\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":8,\"total_tokens\":20}");
        assertEquals("fixture-answer", runAgent());

        assertEquals(2, logs.size());
        var call = JSON.readTree(logs.getFirst());
        var run = JSON.readTree(logs.getLast());
        assertEquals("llm.request", call.required("event").asText());
        assertEquals("agent.run", run.required("event").asText());
        assertEquals(call.required("trace_id"), run.required("trace_id"));
        String headerPrefix = "00-" + call.required("trace_id").asText() + "-" + call.required("span_id").asText();
        assertTrue(traceparent.get().matches(headerPrefix + "-[0-9a-f]{2}"), traceparent.get());
        assertEquals(20, call.required("total_tokens").asInt());
        assertEquals(REQUEST_ID, call.required("gateway_request_id").asText());
        assertTrue(call.required("usage_reported").asBoolean());
        assertFalse(String.join("", logs).contains("fixture-private"));
        assertFalse(String.join("", logs).contains("fixture-answer"));
    }

    @Test
    void marksMissingUsageSeparatelyFromZeroTokens() throws IOException {
        runAgent();

        var call = JSON.readTree(logs.getFirst());
        assertFalse(call.required("usage_reported").asBoolean());
        assertFalse(call.has("total_tokens"));
    }

    @Test
    void reportsBudgetFailureWithoutLoggingTheServerBody() throws IOException {
        status = 429;
        reply = "{\"error\":{\"type\":\"budget_exceeded\",\"message\":\"fixture-private-spend\"}}";

        var error = assertThrows(IOException.class, this::runAgent);
        assertEquals("Бюджет рабочего ключа LiteLLM исчерпан.", error.getMessage());
        var call = JSON.readTree(logs.getFirst());
        assertEquals("budget_exceeded", call.required("error_type").asText());
        assertEquals("error", call.required("status").asText());
        assertFalse(String.join("", logs).contains("fixture-private-spend"));
    }

    @Test
    void reportsGatewayTimeoutWithoutLoggingTheServerBody() throws IOException {
        status = 408;
        reply = "{\"error\":{\"message\":\"fixture-private-upstream-error\"}}";

        var error = assertThrows(IOException.class, this::runAgent);
        assertEquals("LLM-шлюз сообщил о тайм-ауте запроса (HTTP 408).", error.getMessage());
        var call = JSON.readTree(logs.getFirst());
        assertEquals("gateway_timeout", call.required("error_type").asText());
        assertEquals(408, call.required("http_status").asInt());
        assertFalse(String.join("", logs).contains("fixture-private-upstream-error"));
    }

    private String runAgent() throws IOException {
        try (var telemetry = AgentTelemetry.create(null, logs::add);
             var gateway = new HttpModelGateway(endpoint, "fixture-model", "fixture-private-api-key", telemetry)) {
            return new AgentLoop(gateway, List.of(), 0, telemetry).run("fixture-private-prompt");
        }
    }
}
