package com.errandloom.agent.gateway;

import com.errandloom.agent.core.AgentLoop;
import com.errandloom.agent.core.Message;
import com.errandloom.agent.tools.files.ListDirectoryTool;
import com.errandloom.agent.tools.files.ReadFileTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpModelGatewayTest {
    private static final String CHAT_PATH = "/v1/chat/completions";
    private static final String TOOL_REPLY = """
            {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
              "tool_calls":[{"id":"local-call-12","type":"function",
              "function":{"name":"list_directory","arguments":"{}"}}]}}]}
            """;
    private static final String READ_BATCH_REPLY = """
            {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","tool_calls":[
              {"id":"read-alpha","type":"function",
               "function":{"name":"read_file","arguments":"{\\"path\\":\\"alpha.txt\\"}"}},
              {"id":"read-beta","type":"function",
               "function":{"name":"read_file","arguments":"{\\"path\\":\\"beta.txt\\"}"}}
            ]}}]}
            """;
    private static final String TEXT_REPLY = """
            {"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Найдены два файла."}}]}
            """;

    @TempDir
    Path workspace;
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
    void repeatsToolCallAndReturnsItsResultOverHttp() throws IOException {
        Files.writeString(workspace.resolve("beta.txt"), "local test data");
        Files.writeString(workspace.resolve("alpha.txt"), "local test data");
        var requests = new CopyOnWriteArrayList<CapturedRequest>();
        server.createContext(CHAT_PATH, exchange -> {
            try (exchange) {
                requests.add(new CapturedRequest(exchange.getRequestMethod(),
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        new JsonMapper().readTree(exchange.getRequestBody())));
                respond(exchange, 200, requests.size() == 1 ? TOOL_REPLY : TEXT_REPLY);
            }
        });

        try (var gateway = newGateway()) {
            var agent = new AgentLoop(gateway, List.of(new ListDirectoryTool(workspace)), 1);
            assertEquals("Найдены два файла.", agent.run("Покажи файлы"));
        }

        assertEquals(2, requests.size());
        for (CapturedRequest request : requests) {
            assertEquals("POST", request.method());
            assertEquals("Bearer test-gateway-key", request.authorization());
        }
        JsonNode first = requests.getFirst().json();
        assertEquals("test-model", first.path("model").textValue());
        assertTrue(first.path("parallel_tool_calls").isBoolean());
        assertFalse(first.path("parallel_tool_calls").booleanValue());
        assertEquals("Покажи файлы", first.at("/messages/0/content").textValue());
        assertEquals("list_directory", first.at("/tools/0/function/name").textValue());
        assertFalse(first.at("/tools/0/function/parameters/additionalProperties").booleanValue());

        JsonNode history = requests.getLast().json().path("messages");
        assertEquals(3, history.size());
        assertEquals(history.get(0), first.at("/messages/0"));
        assertEquals("assistant", history.at("/1/role").textValue());
        assertEquals("local-call-12", history.at("/1/tool_calls/0/id").textValue());
        assertEquals("{}", history.at("/1/tool_calls/0/function/arguments").textValue());
        assertEquals("tool", history.at("/2/role").textValue());
        assertEquals("local-call-12", history.at("/2/tool_call_id").textValue());
        assertEquals("alpha.txt\nbeta.txt", history.at("/2/content").textValue());
    }

    @Test
    void readsTwoFilesFromOneReplyAfterListingTheDirectory() throws IOException {
        Files.writeString(workspace.resolve("alpha.txt"), "Потерял библиотечную книгу.");
        Files.writeString(workspace.resolve("beta.txt"), "Завтра тренировка.");
        var requests = new CopyOnWriteArrayList<JsonNode>();
        server.createContext(CHAT_PATH, exchange -> {
            try (exchange) {
                requests.add(new JsonMapper().readTree(exchange.getRequestBody()));
                String reply = switch (requests.size()) {
                    case 1 -> TOOL_REPLY;
                    case 2 -> READ_BATCH_REPLY;
                    default -> """
                            {"choices":[{"finish_reason":"stop","message":{"role":"assistant",
                              "content":"Потеряна библиотечная книга."}}]}
                            """;
                };
                respond(exchange, 200, reply);
            }
        });

        try (var gateway = newGateway()) {
            var agent = new AgentLoop(gateway, List.of(new ListDirectoryTool(workspace), new ReadFileTool(workspace)), 3);
            assertEquals("Потеряна библиотечная книга.", agent.run(
                    "В одном из файлов написано, что я что-то потерял. Прочитай файл и скажи, что там написано об этом."));
        }

        assertEquals(3, requests.size());
        assertTrue(requests.get(1).path("parallel_tool_calls").isBoolean());
        assertFalse(requests.get(1).path("parallel_tool_calls").booleanValue());
        JsonNode history = requests.getLast().path("messages");
        assertEquals(6, history.size());
        assertEquals("alpha.txt\nbeta.txt", history.at("/2/content").textValue());
        assertEquals("assistant", history.at("/3/role").textValue());
        assertEquals(2, history.at("/3/tool_calls").size());
        assertEquals("read-alpha", history.at("/3/tool_calls/0/id").textValue());
        assertEquals("read-beta", history.at("/3/tool_calls/1/id").textValue());
        assertEquals("tool", history.at("/4/role").textValue());
        assertEquals("read-alpha", history.at("/4/tool_call_id").textValue());
        assertEquals("Потерял библиотечную книгу.", history.at("/4/content").textValue());
        assertEquals("tool", history.at("/5/role").textValue());
        assertEquals("read-beta", history.at("/5/tool_call_id").textValue());
        assertEquals("Завтра тренировка.", history.at("/5/content").textValue());
    }

    @ParameterizedTest
    @ValueSource(ints = {302, 429})
    void reportsStatusWithoutFollowingRedirectOrExposingBody(int status) throws IOException {
        server.createContext(CHAT_PATH, exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/other");
                respond(exchange, status, "remote response data");
            }
        });
        server.createContext("/other", exchange -> {
            try (exchange) {
                respond(exchange, 200, TEXT_REPLY);
            }
        });

        try (var gateway = newGateway()) {
            IOException error = assertThrows(IOException.class, () -> reply(gateway));
            assertEquals("LLM-шлюз вернул HTTP " + status + ".", error.getMessage());
        }
    }

    @Test
    void rejectsInvalidToolArgumentsBeforeExecution() throws IOException {
        stubReply(TOOL_REPLY.replace("\"arguments\":\"{}\"", "\"arguments\":\"[]\""));
        try (var gateway = newGateway()) {
            assertThrows(IOException.class, () -> reply(gateway));
        }
    }

    @Test
    void rejectsABatchWithDuplicateToolCallIds() throws IOException {
        stubReply(READ_BATCH_REPLY.replace("read-beta", "read-alpha"));
        try (var gateway = newGateway()) {
            IOException error = assertThrows(IOException.class, () -> reply(gateway));
            assertEquals("Некорректный ответ LLM-шлюза.", error.getMessage());
        }
    }

    @Test
    void rejectsABatchWithInvalidArgumentsInTheSecondCall() throws IOException {
        stubReply(READ_BATCH_REPLY.replace(
                "\"arguments\":\"{\\\"path\\\":\\\"beta.txt\\\"}\"", "\"arguments\":\"[]\""));
        try (var gateway = newGateway()) {
            IOException error = assertThrows(IOException.class, () -> reply(gateway));
            assertEquals("Некорректный ответ LLM-шлюза.", error.getMessage());
        }
    }

    @Test
    void rejectsCleartextForARemoteGateway() {
        assertThrows(IllegalStateException.class, () ->
                new HttpModelGateway(URI.create("http://gateway.example/v1/chat/completions"),
                        "test-model", "test-gateway-key"));
    }

    @Test
    void requestsFloatEmbeddingsOnTheSameGatewayWithTheModelDefaultDimensions() throws IOException {
        var requests = new CopyOnWriteArrayList<CapturedRequest>();
        String vector = String.join(",", Collections.nCopies(256, "0.5"));
        server.createContext("/v1/embeddings", exchange -> {
            try (exchange) {
                requests.add(new CapturedRequest(exchange.getRequestMethod(),
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        new JsonMapper().readTree(exchange.getRequestBody())));
                respond(exchange, 200, "{\"data\":[{\"index\":0,\"embedding\":[" + vector + "]}]}");
            }
        });

        try (var gateway = newGateway()) {
            float[] embedding = gateway.embed("yandex-memory-doc", "Имя испытательного стенда");
            assertEquals(256, embedding.length);
            assertEquals(0.5f, embedding[0]);
        }

        assertEquals(1, requests.size());
        var request = requests.getFirst();
        assertEquals("POST", request.method());
        assertEquals("Bearer test-gateway-key", request.authorization());
        assertEquals("yandex-memory-doc", request.json().path("model").textValue());
        assertEquals("Имя испытательного стенда", request.json().path("input").textValue());
        assertEquals("float", request.json().path("encoding_format").textValue());
        assertFalse(request.json().has("dimensions"));
    }

    @Test
    void rejectsAnEmbeddingWithUnexpectedDimensions() throws IOException {
        server.createContext("/v1/embeddings", exchange -> {
            try (exchange) {
                respond(exchange, 200, "{\"data\":[{\"index\":0,\"embedding\":[1.0,0.0]}]}");
            }
        });

        try (var gateway = newGateway()) {
            var error = assertThrows(IOException.class, () -> gateway.embed("yandex-memory-query", "Стенд"));
            assertEquals("Некорректный ответ LLM-шлюза.", error.getMessage());
        }
    }

    private HttpModelGateway newGateway() {
        URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + CHAT_PATH);
        return new HttpModelGateway(endpoint, "test-model", "test-gateway-key");
    }

    private Message.Assistant reply(HttpModelGateway gateway) throws IOException {
        return gateway.complete(List.of(new Message.User("Покажи файлы")),
                List.of(new ListDirectoryTool(workspace).definition()));
    }

    private void stubReply(String body) {
        server.createContext(CHAT_PATH, exchange -> {
            try (exchange) {
                respond(exchange, 200, body);
            }
        });
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private record CapturedRequest(String method, String authorization, JsonNode json) {}
}
