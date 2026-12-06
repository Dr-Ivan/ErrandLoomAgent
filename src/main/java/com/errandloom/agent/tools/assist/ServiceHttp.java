package com.errandloom.agent.tools.assist;

import com.errandloom.agent.core.Tool;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class ServiceHttp implements AutoCloseable {
    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public static URI configuredHttps(String value, String setting) {
        try {
            URI uri = URI.create(value);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawFragment() == null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Report only the name of the invalid setting.
        }
        throw new IllegalStateException("Укажи в " + setting + " корректный адрес HTTPS.");
    }

    public byte[] send(HttpRequest request, String service, int... successStatuses) throws Tool.Rejected {
        var body = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), 1024 * 1024);
        var pending = client.sendAsync(request, body);
        try {
            var response = pending.get(15, TimeUnit.SECONDS);
            int status = response.statusCode();
            if (Arrays.stream(successStatuses).noneMatch(expected -> expected == status)) {
                throw new Tool.Rejected(service + " вернул HTTP " + status + ".");
            }
            return response.body();
        } catch (InterruptedException exception) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new Tool.Rejected("Запрос к сервису «" + service + "» прерван.");
        } catch (TimeoutException exception) {
            pending.cancel(true);
            throw new Tool.Rejected("Истекло время ожидания сервиса «" + service + "».");
        } catch (ExecutionException exception) {
            throw new Tool.Rejected("Сбой соединения с сервисом «" + service + "» или превышен лимит ответа.");
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
