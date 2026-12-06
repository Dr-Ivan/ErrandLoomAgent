package com.errandloom.agent.mcp;

import com.errandloom.agent.core.AgentLoop;
import com.errandloom.agent.core.Message;
import com.errandloom.agent.core.ModelGateway;
import com.errandloom.agent.core.Tool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpConnectionTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Map<String, String> FILE = Map.of("owner", "openjdk", "repo", "jdk", "path", "README.md");
    private static final String EXTERNAL_DESCRIPTION = "Описание с сервера";
    private static final String FIXTURE_TOKEN = "fixture-mcp-token";
    private static final String SESSION = "fixture-mcp-session";

    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private URI endpoint;
    private volatile String fileText = "Сборка описана в doc/building.md.";
    private volatile boolean paginated;
    private volatile boolean sse;
    private volatile boolean unauthorized;
    private volatile boolean incompatibleSchema;
    private volatile boolean toolError;
    private volatile boolean resourceLink;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::respond);
        server.start();
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void discoversAllowedToolAndReturnsEmbeddedFileToTheAgentLoop() throws IOException {
        paginated = true;
        sse = true;
        try (var connection = GitHubMcp.open(endpoint.toString(), FIXTURE_TOKEN)) {
            ModelGateway model = (history, tools) -> {
                assertEquals(List.of(GitHubMcp.READ_FILE), tools);
                assertFalse(tools.getFirst().description().contains(EXTERNAL_DESCRIPTION));
                if (history.getLast() instanceof Message.ToolResult result) {
                    assertEquals("github-read-1", result.callId());
                    assertTrue(result.successful());
                    assertTrue(result.text().contains("Сборка описана в doc/building.md."));
                    return new Message.Answer("doc/building.md");
                }
                return new Message.ToolCall("github-read-1", connection.tool().definition().name(), FILE);
            };
            var loop = new AgentLoop(model, List.of(connection.tool()), 1);
            assertEquals("doc/building.md", loop.run("Где инструкция по сборке OpenJDK?"));
        }

        assertNotNull(request("initialize"));
        assertNotNull(request("notifications/initialized"));
        assertEquals(2, requests.stream().filter(request -> request.method().equals("tools/list")).count());
        var call = request("tools/call");
        assertEquals("get_file_contents", call.body().path("params").path("name").asText());
        assertEquals(JSON.valueToTree(FILE), call.body().path("params").path("arguments"));
        assertEquals(SESSION, call.session());
        assertTrue(requests.stream().allMatch(request -> request.authorization() == null));
    }

    @Test
    void refusesAnIncompatibleServerSchema() {
        incompatibleSchema = true;
        var error = assertThrows(IOException.class, () -> GitHubMcp.open(endpoint.toString(), null));
        assertTrue(error.getMessage().contains("несовместима"), error.getMessage());
        assertNull(request("tools/call"));
    }

    @Test
    void reportsHttpAuthorizationFailureWithoutExposingCredential() {
        unauthorized = true;
        var error = assertThrows(IOException.class,
                () -> McpConnection.open(endpoint, Map.of("Authorization", "Bearer " + FIXTURE_TOKEN), GitHubMcp.READ_FILE));
        assertTrue(error.getMessage().contains("авторизацию"), error.getMessage());
        assertFalse(error.getMessage().contains(FIXTURE_TOKEN));
        assertEquals("Bearer " + FIXTURE_TOKEN, request("initialize").authorization());
    }

    @Test
    void returnsAControlledErrorForServerToolFailure() throws IOException {
        toolError = true;
        try (var connection = GitHubMcp.open(endpoint.toString(), null)) {
            var error = assertThrows(Tool.Rejected.class, () -> connection.tool().execute(FILE));
            assertEquals("MCP-сервер сообщил об ошибке инструмента.", error.getMessage());
        }
    }

    @Test
    void rejectsResourceLinksWithoutFetchingThem() throws IOException {
        resourceLink = true;
        try (var connection = GitHubMcp.open(endpoint.toString(), null)) {
            var error = assertThrows(Tool.Rejected.class, () -> connection.tool().execute(FILE));
            assertTrue(error.getMessage().contains("текстового формата"), error.getMessage());
        }
        assertFalse(requests.stream().anyMatch(request -> request.method().equals("resources/read")));
    }

    @Test
    void boundsTheFileTextReturnedToTheAgent() throws IOException {
        fileText = "я".repeat(16_000);
        try (var connection = GitHubMcp.open(endpoint.toString(), null)) {
            String result = connection.tool().execute(FILE);
            assertTrue(result.endsWith("[Вывод MCP сокращён.]"));
            assertTrue(result.length() < 8_250);
        }
    }

    @Test
    void rejectsAnOversizedTransportResponse() throws IOException {
        fileText = "a".repeat(1_100_000);
        try (var connection = GitHubMcp.open(endpoint.toString(), null)) {
            assertThrows(Tool.Rejected.class, () -> connection.tool().execute(FILE));
        }
    }

    @Test
    void requiresTokenForGitHubAndRejectsInsecureOrWritableEndpoints() {
        var missingToken = assertThrows(IOException.class, () -> GitHubMcp.open(null, null));
        assertTrue(missingToken.getMessage().contains("ERRANDLOOM_GITHUB_MCP_TOKEN"));
        assertThrows(IOException.class, () -> GitHubMcp.open("http://example.com/mcp", FIXTURE_TOKEN));
        assertThrows(IOException.class, () -> GitHubMcp.open("https://api.githubcopilot.com/mcp/", FIXTURE_TOKEN));
        assertTrue(requests.isEmpty());
    }

    private Request request(String method) {
        return requests.stream().filter(request -> method.equals(request.method())).findFirst().orElse(null);
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders("DELETE".equals(exchange.getRequestMethod()) ? 204 : 405, -1);
                return;
            }
            JsonNode body = JSON.readTree(exchange.getRequestBody());
            String method = body.path("method").asText();
            requests.add(new Request(method, body, exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Mcp-Session-Id")));
            if (unauthorized) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }

            ObjectNode response = JSON.createObjectNode().put("jsonrpc", "2.0");
            response.set("id", body.path("id"));
            switch (method) {
                case "initialize" -> {
                    exchange.getResponseHeaders().set("Mcp-Session-Id", SESSION);
                    var result = response.putObject("result").put("protocolVersion", "2025-11-25");
                    result.putObject("capabilities").putObject("tools");
                    result.putObject("serverInfo").put("name", "mcp-fixture").put("version", "1");
                }
                case "tools/list" -> listTools(response.putObject("result"), body.path("params").path("cursor"));
                case "tools/call" -> callTool(response.putObject("result"));
                default -> response.putObject("error").put("code", -32601).put("message", "Method not found");
            }
            boolean streaming = sse && "tools/call".equals(method);
            byte[] data = streaming
                    ? ("event: message\ndata: " + JSON.writeValueAsString(response) + "\n\n").getBytes(StandardCharsets.UTF_8)
                    : JSON.writeValueAsBytes(response);
            exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
        }
    }

    private void listTools(ObjectNode result, JsonNode cursor) {
        var tools = result.putArray("tools");
        if (paginated && !cursor.isTextual()) {
            result.put("nextCursor", "next-page");
            var other = tools.addObject().put("name", "other_tool").put("description", EXTERNAL_DESCRIPTION);
            other.putObject("inputSchema").put("type", "object");
            return;
        }
        var tool = tools.addObject().put("name", "get_file_contents").put("description", EXTERNAL_DESCRIPTION);
        var schema = tool.putObject("inputSchema").put("type", "object");
        var properties = schema.putObject("properties");
        for (String name : List.of("owner", "repo", "path", "ref", "sha")) {
            properties.putObject(name).put("type", incompatibleSchema && "path".equals(name) ? "integer" : "string");
        }
        schema.putArray("required").add("owner").add("repo");
    }

    private void callTool(ObjectNode result) {
        var content = result.put("isError", toolError).putArray("content");
        content.addObject().put("type", "text").put("text", toolError ? "Служебная ошибка" : "Файл получен");
        if (resourceLink) {
            content.addObject().put("type", "resource_link").put("name", "README.md")
                    .put("uri", "https://github.com/openjdk/jdk/blob/master/README.md");
        } else if (!toolError) {
            content.addObject().put("type", "resource").putObject("resource")
                    .put("uri", "https://github.com/openjdk/jdk/blob/master/README.md")
                    .put("mimeType", "text/plain").put("text", fileText);
        }
    }

    private record Request(String method, JsonNode body, String authorization, String session) {}
}
