package com.errandloom.agent.tools.search;

import com.errandloom.agent.core.AgentLoop;
import com.errandloom.agent.core.Message;
import com.errandloom.agent.core.Tool;
import com.errandloom.agent.tools.assist.ServiceHttp;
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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YandexWebSearchTest {
    private static final JsonMapper JSON = new JsonMapper();
    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private URI endpoint;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v2/web/search");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void modelCallsSearchAndReceivesSourcesFromTheProviderResponse() throws IOException {
        var sent = new AtomicReference<JsonNode>();
        var authorization = new AtomicReference<String>();
        var method = new AtomicReference<String>();
        server.createContext("/v2/web/search", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                method.set(exchange.getRequestMethod());
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                sent.set(JSON.readTree(exchange.getRequestBody()));
                String xml = """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <yandexsearch><response><results><grouping><group>
                          <doc><url>https://docs.example.org/guide</url><title>Руководство</title>
                            <passages><passage>Пример <hlword>поиска</hlword></passage></passages></doc>
                          <doc><url>file:///report</url><title>Некорректная ссылка</title></doc>
                          <doc><url>https://docs.example.org/guide</url><title>Повтор</title></doc>
                        </group></grouping></results></response></yandexsearch>
                        """;
                byte[] output = JSON.writeValueAsBytes(Map.of("rawData",
                        Base64.getEncoder().encodeToString(xml.getBytes(StandardCharsets.UTF_8))));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, output.length);
                exchange.getResponseBody().write(output);
            }
        });

        try (var http = new ServiceHttp()) {
            Tool search = new YandexWebSearch(http, endpoint, "fixture-folder", "fixture-key").tool();
            var loop = new AgentLoop((history, tools) -> {
                assertEquals(List.of("web_search"), tools.stream().map(Tool.Definition::name).toList());
                if (history.getLast() instanceof Message.ToolResult result) {
                    var results = JSON.readTree(result.text()).required("results");
                    assertTrue(result.successful());
                    assertEquals(1, results.size());
                    assertEquals("https://docs.example.org/guide", results.get(0).path("url").asText());
                    assertEquals("Пример поиска", results.get(0).path("snippet").asText());
                    assertFalse(result.text().contains("fixture-key"));
                    return new Message.Answer("Источник найден.");
                }
                return new Message.ToolCall("search", "web_search", Map.of("query", "документация проекта"));
            }, List.of(search), 1);
            assertEquals("Источник найден.", loop.run("Найди документацию."));
        }
        assertEquals(1, requests.get());
        assertEquals("POST", method.get());
        assertEquals("Api-Key fixture-key", authorization.get());
        assertEquals("fixture-folder", sent.get().path("folderId").asText());
        assertEquals("документация проекта", sent.get().at("/query/queryText").asText());
        assertEquals("FORMAT_XML", sent.get().path("responseFormat").asText());
    }

    @Test
    void doesNotSendAnOversizedQueryOrFollowARedirect() throws IOException {
        server.createContext("/v2/web/search", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.getResponseHeaders().set("Location", "/elsewhere");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/elsewhere", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.sendResponseHeaders(404, -1);
            }
        });
        try (var http = new ServiceHttp()) {
            Tool search = new YandexWebSearch(http, endpoint, "fixture-folder", "fixture-key").tool();
            assertThrows(Tool.Rejected.class, () -> search.execute(Map.of("query", "а".repeat(201))));
            assertEquals(0, requests.get());
            var error = assertThrows(Tool.Rejected.class, () -> search.execute(Map.of("query", "веб")));
            assertEquals("Yandex Search API вернул HTTP 302.", error.getMessage());
            assertEquals(1, requests.get());
        }
    }
}
