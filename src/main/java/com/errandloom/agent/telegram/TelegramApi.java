package com.errandloom.agent.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class TelegramApi implements AutoCloseable {
    private static final URI PUBLIC_API = URI.create("https://api.telegram.org/");
    private static final JsonMapper JSON = new JsonMapper();
    private static final int POLL_SECONDS = 5;
    private static final int MAX_RESPONSE = 1024 * 1024;
    private final URI base;
    private final String token;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    TelegramApi(String token) {
        this(PUBLIC_API, token);
    }

    TelegramApi(URI base, String token) {
        this.base = base;
        this.token = token;
    }

    long botId() throws IOException {
        var id = call("getMe", JSON.createObjectNode(), 10).path("id");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
            throw invalidResponse();
        }
        return id.longValue();
    }

    JsonNode updates(Long offset) throws IOException {
        var request = JSON.createObjectNode().put("timeout", POLL_SECONDS).put("limit", 20);
        request.putArray("allowed_updates").add("message");
        if (offset != null) {
            request.put("offset", offset);
        }
        var result = call("getUpdates", request, POLL_SECONDS + 8);
        if (!result.isArray()) {
            throw invalidResponse();
        }
        return result;
    }

    void sendMessage(long chatId, String text) throws IOException {
        var request = JSON.createObjectNode().put("chat_id", chatId).put("text", text);
        request.putObject("link_preview_options").put("is_disabled", true);
        call("sendMessage", request, 10);
    }

    private JsonNode call(String method, ObjectNode body, int timeout) throws IOException {
        var request = HttpRequest.newBuilder(base.resolve("/bot" + token + "/" + method))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)))
                .build();
        var pending = http.sendAsync(request,
                HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_RESPONSE));
        HttpResponse<byte[]> response;
        try {
            response = pending.get(timeout, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("Запрос к Telegram прерван.");
        } catch (TimeoutException exception) {
            pending.cancel(true);
            throw new IOException("Истекло время ожидания Telegram.");
        } catch (ExecutionException exception) {
            throw new IOException("Не удалось получить ответ от Telegram.");
        }
        JsonNode envelope;
        try {
            envelope = JSON.readTree(response.body());
        } catch (IOException exception) {
            if (response.statusCode() != 200) {
                throw new Failure(response.statusCode(), 0);
            }
            throw invalidResponse();
        }
        if (envelope == null || !envelope.isObject()) {
            if (response.statusCode() != 200) {
                throw new Failure(response.statusCode(), 0);
            }
            throw invalidResponse();
        }
        if (response.statusCode() != 200 || !envelope.path("ok").asBoolean()) {
            int code = envelope.path("error_code").asInt(response.statusCode());
            throw new Failure(code, envelope.path("parameters").path("retry_after").asInt(0));
        }
        return envelope.path("result");
    }

    private static IOException invalidResponse() {
        return new IOException("Telegram вернул некорректный ответ.");
    }

    @Override
    public void close() {
        http.close();
    }

    static final class Failure extends IOException {
        private final int code;
        private final int retryAfter;

        Failure(int code, int retryAfter) {
            super("Telegram Bot API вернул код " + code + ".");
            this.code = code;
            this.retryAfter = Math.max(0, retryAfter);
        }

        int code() {
            return code;
        }

        int retryAfter() {
            return retryAfter;
        }
    }
}
