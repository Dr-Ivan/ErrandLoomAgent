package com.errandloom.agent.mcp;

import com.errandloom.agent.core.Tool;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import io.modelcontextprotocol.spec.McpSchema;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

public final class McpConnection implements AutoCloseable {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int MAX_RESULT_LENGTH = 8 * 1024;
    private static final int MAX_TOOL_PAGES = 8;
    private static final String TRUNCATED = "\n[Вывод MCP сокращён.]";

    private final McpSyncClient client;
    private final Tool tool;

    private McpConnection(McpSyncClient client, Tool.Definition definition) {
        this.client = client;
        this.tool = new RemoteTool(client, definition);
    }

    static McpConnection open(URI endpoint, Map<String, String> headers, Tool.Definition approved) throws IOException {
        var request = HttpRequest.newBuilder().timeout(REQUEST_TIMEOUT);
        headers.forEach(request::header);
        var transport = HttpClientStreamableHttpTransport.builder(endpoint.getScheme() + "://" + endpoint.getRawAuthority())
                .endpoint(endpoint.getRawPath().isEmpty() ? "/" : endpoint.getRawPath())
                .customizeClient(builder -> builder.connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER))
                .requestBuilder(request)
                .maxResponseSize(MAX_RESPONSE_BYTES)
                .build();
        var client = McpClient.sync(transport)
                .requestTimeout(REQUEST_TIMEOUT)
                .initializationTimeout(REQUEST_TIMEOUT)
                .build();
        var connection = new McpConnection(client, approved);
        try {
            client.initialize();
            checkSchema(findTool(client, approved.name()).inputSchema(), approved);
            return connection;
        } catch (IOException | RuntimeException exception) {
            try {
                connection.close();
            } catch (RuntimeException closeFailure) {
                exception.addSuppressed(closeFailure);
            }
            if (exception instanceof IOException ioException) {
                throw ioException;
            }
            throw failure("Не удалось подключиться к MCP-серверу.", exception);
        }
    }

    public Tool tool() {
        return tool;
    }

    @Override
    public void close() {
        if (!client.closeGracefully()) {
            client.close();
        }
    }

    private static McpSchema.Tool findTool(McpSyncClient client, String name) throws IOException {
        String cursor = null;
        for (int page = 0; page < MAX_TOOL_PAGES; page++) {
            var result = client.listTools(cursor);
            for (var discovered : result.tools()) {
                if (name.equals(discovered.name())) {
                    return discovered;
                }
            }
            cursor = result.nextCursor();
            if (cursor == null || cursor.isBlank()) {
                break;
            }
        }
        throw new IOException("MCP-сервер не предоставил инструмент " + name + ".");
    }

    private static void checkSchema(Map<String, Object> schema, Tool.Definition approved) throws IOException {
        if (schema == null || !"object".equals(schema.get("type"))
                || !(schema.get("properties") instanceof Map<?, ?> properties)) {
            throw incompatibleSchema();
        }
        for (String name : approved.parameters().keySet()) {
            if (!(properties.get(name) instanceof Map<?, ?> field) || !"string".equals(field.get("type"))) {
                throw incompatibleSchema();
            }
        }
        Object required = schema.get("required");
        if (required != null) {
            if (!(required instanceof List<?> names)) {
                throw incompatibleSchema();
            }
            for (Object name : names) {
                if (!(name instanceof String parameterName)) {
                    throw incompatibleSchema();
                }
                var parameter = approved.parameters().get(parameterName);
                if (parameter == null || !parameter.required()) {
                    throw incompatibleSchema();
                }
            }
        }
    }

    private static IOException incompatibleSchema() {
        return new IOException("Схема инструмента MCP несовместима с параметрами приложения.");
    }

    private static IOException failure(String message, Exception exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof McpHttpClientTransportAuthorizationException) {
                return new IOException("MCP-сервер отклонил авторизацию. Проверь токен и права доступа.", exception);
            }
            if (cause instanceof TimeoutException || cause instanceof HttpTimeoutException) {
                return new IOException("Истекло время ожидания ответа MCP-сервера.", exception);
            }
        }
        return new IOException(message, exception);
    }

    private record RemoteTool(McpSyncClient client, Tool.Definition definition) implements Tool {
        @Override
        public String execute(Map<String, String> arguments) throws IOException {
            var request = McpSchema.CallToolRequest.builder(definition.name())
                    .arguments(new LinkedHashMap<String, Object>(arguments))
                    .build();
            McpSchema.CallToolResult response;
            try {
                response = client.callTool(request);
            } catch (RuntimeException exception) {
                throw new Rejected(failure("Не удалось получить результат инструмента MCP.", exception).getMessage());
            }
            if (response == null || Boolean.TRUE.equals(response.isError())) {
                throw new Rejected("MCP-сервер сообщил об ошибке инструмента.");
            }
            return textResult(response);
        }
    }

    private static String textResult(McpSchema.CallToolResult result) throws Tool.Rejected {
        if (result.content() == null || result.content().isEmpty()) {
            throw new Tool.Rejected("MCP-сервер вернул пустой результат.");
        }
        var output = new StringBuilder();
        for (var item : result.content()) {
            String text = switch (item) {
                case McpSchema.TextContent plain -> plain.text();
                case McpSchema.EmbeddedResource embedded
                        when embedded.resource() instanceof McpSchema.TextResourceContents resource -> resource.text();
                default -> throw new Tool.Rejected("MCP-сервер вернул результат вне поддерживаемого текстового формата.");
            };
            if (text == null || text.isEmpty()) {
                continue;
            }
            if (!output.isEmpty() && output.length() < MAX_RESULT_LENGTH) {
                output.append('\n');
            }
            int remaining = MAX_RESULT_LENGTH - output.length();
            if (text.length() > remaining) {
                int end = remaining;
                if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
                    end--;
                }
                return output.append(text, 0, end).append(TRUNCATED).toString();
            }
            output.append(text);
        }
        if (output.isEmpty()) {
            throw new Tool.Rejected("MCP-сервер вернул пустой результат.");
        }
        return output.toString();
    }
}
