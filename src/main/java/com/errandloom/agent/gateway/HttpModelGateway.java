package com.errandloom.agent.gateway;

import com.errandloom.agent.core.Message;
import com.errandloom.agent.core.ModelGateway;
import com.errandloom.agent.core.Tool;
import com.errandloom.agent.observability.AgentTelemetry;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.api.trace.SpanKind;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class HttpModelGateway implements ModelGateway, AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    public static final int EMBEDDING_DIMENSIONS = 256;

    private final URI endpoint;
    private final String model;
    private final String apiKey;
    private final HttpClient client;
    private final AgentTelemetry telemetry;

    HttpModelGateway(URI endpoint, String model, String apiKey) {
        this(endpoint, model, apiKey, AgentTelemetry.noop());
    }

    HttpModelGateway(URI endpoint, String model, String apiKey, AgentTelemetry telemetry) {
        validateEndpoint(endpoint);
        if (apiKey.isBlank() || apiKey.chars().anyMatch(character -> character < 33 || character > 126)) {
            throw new IllegalStateException("Ключ LLM-шлюза должен состоять из печатных ASCII-символов без пробелов.");
        }
        this.endpoint = endpoint;
        this.model = model;
        this.apiKey = apiKey;
        this.telemetry = telemetry;
        this.client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public static HttpModelGateway fromEnvironment() {
        return fromEnvironment(AgentTelemetry.noop());
    }

    public static HttpModelGateway fromEnvironment(AgentTelemetry telemetry) {
        String endpointValue = requiredSetting("ERRANDLOOM_LLM_ENDPOINT");
        URI endpoint;
        try {
            endpoint = URI.create(endpointValue);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("ERRANDLOOM_LLM_ENDPOINT должен содержать корректный URI шлюза.");
        }
        return new HttpModelGateway(endpoint, requiredSetting("ERRANDLOOM_LLM_MODEL"),
                requiredSetting("ERRANDLOOM_LLM_API_KEY"), telemetry);
    }

    @Override
    public Message.Assistant complete(List<Message> history, List<Tool.Definition> tools) throws IOException {
        try (var operation = telemetry.start("llm.request", SpanKind.CLIENT)) {
            operation.attribute("model", model);
            JsonNode root = readJson(send(endpoint, chatBody(history, tools), operation));
            recordUsage(root.path("usage"), operation, "prompt_tokens", "completion_tokens", "total_tokens");
            Message.Assistant reply = readReply(root);
            operation.success();
            return reply;
        }
    }

    public int requestBytes(List<Message> history, List<Tool.Definition> tools) throws IOException {
        return chatBody(history, tools).length;
    }

    private byte[] chatBody(List<Message> history, List<Tool.Definition> tools) throws IOException {
        ObjectNode payload = JSON.createObjectNode()
                .put("model", model)
                .put("stream", false);

        var messages = payload.putArray("messages");
        for (Message message : history) {
            writeMessage(messages.addObject(), message);
        }

        if (!tools.isEmpty()) {
            payload.put("parallel_tool_calls", false);
            var toolDefinitions = payload.putArray("tools");
            for (Tool.Definition tool : tools) {
                writeToolDefinition(toolDefinitions.addObject(), tool);
            }
        }

        return JSON.writeValueAsBytes(payload);
    }

    public float[] embed(String modelAlias, String text) throws IOException {
        if (!endpoint.getPath().endsWith("/chat/completions")) {
            throw new IOException("Для памяти нужен адрес чата шлюза с окончанием /chat/completions.");
        }
        URI embeddings = endpoint.resolve("../embeddings");
        var payload = JSON.createObjectNode()
                .put("model", modelAlias)
                .put("input", text)
                .put("encoding_format", "float");
        try (var operation = telemetry.start("llm.embedding", SpanKind.CLIENT)) {
            operation.attribute("model", modelAlias);
            var root = readJson(send(embeddings, JSON.writeValueAsBytes(payload), operation));
            recordUsage(root.path("usage"), operation, "prompt_tokens", "total_tokens");
            var data = root.path("data");
            var row = data.path(0);
            var vector = row.path("embedding");
            if (!data.isArray() || data.size() != 1 || !row.path("index").isIntegralNumber()
                    || row.path("index").asInt() != 0 || !vector.isArray() || vector.size() != EMBEDDING_DIMENSIONS) {
                throw invalidReply();
            }
            float[] result = new float[EMBEDDING_DIMENSIONS];
            boolean nonZero = false;
            for (int i = 0; i < result.length; i++) {
                JsonNode component = vector.get(i);
                if (!component.isNumber() || !Float.isFinite(component.floatValue())) {
                    throw invalidReply();
                }
                result[i] = component.floatValue();
                nonZero |= result[i] != 0;
            }
            if (!nonZero) {
                throw invalidReply();
            }
            operation.success();
            return result;
        }
    }

    @Override
    public void close() {
        client.close();
    }

    private static void writeToolDefinition(ObjectNode target, Tool.Definition definition) {
        var function = target.put("type", "function").putObject("function");
        function.put("name", definition.name());
        function.put("description", definition.description());

        var parameters = function.putObject("parameters");
        parameters.put("type", "object");
        var properties = parameters.putObject("properties");
        var required = JSON.createArrayNode();

        for (var entry : definition.parameters().entrySet()) {
            String name = entry.getKey();
            Tool.Parameter parameter = entry.getValue();
            properties.putObject(name)
                    .put("type", "string")
                    .put("description", parameter.description());
            if (parameter.required()) {
                required.add(name);
            }
        }

        if (!required.isEmpty()) {
            parameters.set("required", required);
        }
        parameters.put("additionalProperties", false);
    }

    private static void writeMessage(ObjectNode target, Message message) throws JsonProcessingException {
        switch (message) {
            case Message.SystemPolicy policy -> target.put("role", "system").put("content", policy.text());
            case Message.WorkspaceContext context -> target.put("role", "user")
                    .put("content", "Контекст рабочей папки (JSON)\n" + context.json());
            case Message.MemoryContext context -> target.put("role", "user")
                    .put("content", "Данные памяти (JSON)\n" + context.json());
            case Message.User user -> target.put("role", "user").put("content", user.text());
            case Message.Answer answer -> target.put("role", "assistant").put("content", answer.text());
            case Message.ToolRequest request -> {
                target.put("role", "assistant");
                var calls = target.putArray("tool_calls");
                for (Message.ToolCall call : request.calls()) {
                    var function = calls.addObject()
                            .put("id", call.id())
                            .put("type", "function")
                            .putObject("function");
                    function.put("name", call.name());
                    function.put("arguments", JSON.writeValueAsString(call.arguments()));
                }
            }
            case Message.ToolResult result -> target.put("role", "tool")
                    .put("tool_call_id", result.callId())
                    .put("content", result.text());
        }
    }

    private String send(URI requestEndpoint, byte[] json, AgentTelemetry.Operation operation) throws IOException {
        var requestBuilder = HttpRequest.newBuilder(requestEndpoint)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        telemetry.injectTrace(requestBuilder);
        HttpRequest request = requestBuilder.POST(HttpRequest.BodyPublishers.ofByteArray(json)).build();

        var bodyHandler = HttpResponse.BodyHandlers.limiting(
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), MAX_RESPONSE_BYTES);
        var pending = client.sendAsync(request, bodyHandler);
        HttpResponse<String> response;
        try {
            response = pending.get(RESPONSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Запрос к LLM-шлюзу прерван.");
        } catch (TimeoutException exception) {
            pending.cancel(true);
            operation.attribute("error_type", "gateway_timeout");
            throw new IOException("Истекло время ожидания ответа LLM-шлюза.");
        } catch (ExecutionException exception) {
            throw new IOException("Сбой соединения с LLM-шлюзом или превышен лимит размера ответа.");
        }

        int status = response.statusCode();
        operation.attribute("http_status", status);
        response.headers().firstValue("x-litellm-call-id")
                .filter(id -> id.matches("[0-9a-fA-F-]{36}"))
                .ifPresent(id -> operation.attribute("gateway_request_id", id));
        if (status < 200 || status >= 300) {
            if (isBudgetExceeded(response.body())) {
                operation.attribute("error_type", "budget_exceeded");
                throw new IOException("Бюджет рабочего ключа LiteLLM исчерпан.");
            }
            if (status == 408 || status == 504) {
                operation.attribute("error_type", "gateway_timeout");
                throw new IOException("LLM-шлюз сообщил о тайм-ауте запроса (HTTP " + status + ").");
            }
            throw new IOException("LLM-шлюз вернул HTTP " + status + ".");
        }
        return response.body();
    }

    private static boolean isBudgetExceeded(String response) {
        try {
            JsonNode error = readJson(response).path("error");
            return "budget_exceeded".equals(error.path("type").asText())
                    || "budget_exceeded".equals(error.path("code").asText())
                    || error.path("message").asText().startsWith("Budget has been exceeded!");
        } catch (IOException exception) {
            return false;
        }
    }

    private static void recordUsage(JsonNode usage, AgentTelemetry.Operation operation, String... counters) {
        boolean reported = true;
        for (String counter : counters) {
            JsonNode value = usage.path(counter);
            if (value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0) {
                operation.attribute(counter, value.longValue());
            } else {
                reported = false;
            }
        }
        operation.attribute("usage_reported", reported);
    }

    private static Message.Assistant readReply(JsonNode root) throws IOException {
        JsonNode choices = root.path("choices");
        JsonNode choice = choices.path(0);
        JsonNode message = choice.path("message");
        if (!choices.isArray() || choices.size() != 1 || !"assistant".equals(message.path("role").textValue())) {
            throw invalidReply();
        }

        String finishReason = choice.path("finish_reason").textValue();
        if ("length".equals(finishReason) || "content_filter".equals(finishReason)) {
            throw new IOException("LLM-шлюз вернул незавершённый ответ.");
        }

        JsonNode calls = message.path("tool_calls");
        if (calls.isMissingNode() || calls.isNull() || (calls.isArray() && calls.isEmpty())) {
            String text = message.path("content").textValue();
            if (text == null || text.isBlank() || "tool_calls".equals(finishReason)) {
                throw invalidReply();
            }
            return new Message.Answer(text);
        }
        if (!calls.isArray()) {
            throw invalidReply();
        }
        if (calls.size() == 1) {
            return readToolCall(calls.get(0));
        }

        var batch = new ArrayList<Message.ToolCall>(calls.size());
        for (JsonNode call : calls) {
            batch.add(readToolCall(call));
        }
        try {
            return new Message.ToolCalls(batch);
        } catch (IllegalArgumentException exception) {
            throw invalidReply();
        }
    }

    private static Message.ToolCall readToolCall(JsonNode call) throws IOException {
        JsonNode function = call.path("function");
        String id = call.path("id").textValue();
        String name = function.path("name").textValue();
        String arguments = function.path("arguments").textValue();
        if (!"function".equals(call.path("type").textValue()) || id == null || id.isBlank()
                || name == null || name.isBlank() || arguments == null) {
            throw invalidReply();
        }
        JsonNode argumentObject = readJson(arguments);
        if (!argumentObject.isObject()) {
            throw invalidReply();
        }
        var values = new LinkedHashMap<String, String>();
        for (var entry : argumentObject.properties()) {
            String value = entry.getValue().textValue();
            if (value == null) {
                throw invalidReply();
            }
            values.put(entry.getKey(), value);
        }
        return new Message.ToolCall(id, name, values);
    }

    private static JsonNode readJson(String source) throws IOException {
        try {
            JsonNode result = JSON.readTree(source);
            if (result == null) {
                throw invalidReply();
            }
            return result;
        } catch (JsonProcessingException exception) {
            throw invalidReply();
        }
    }

    private static IOException invalidReply() {
        return new IOException("Некорректный ответ LLM-шлюза.");
    }

    private static String requiredSetting(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Укажи переменную окружения " + name + ".");
        }
        return value.strip();
    }

    private static void validateEndpoint(URI uri) {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() > 65535) {
            throw new IllegalStateException("Ожидается адрес LLM-шлюза без логина, параметров и фрагмента.");
        }
        boolean loopback = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "[::1]".equals(host);
        if (!"https".equalsIgnoreCase(scheme) && !("http".equalsIgnoreCase(scheme) && loopback)) {
            throw new IllegalStateException("Для LLM-шлюза нужен HTTPS или локальный HTTP на loopback.");
        }
    }
}

