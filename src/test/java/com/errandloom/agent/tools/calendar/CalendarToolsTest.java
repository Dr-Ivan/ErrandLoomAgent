package com.errandloom.agent.tools.calendar;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.tools.assist.ServiceHttp;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CalendarToolsTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final ZoneId ZONE = ZoneId.of("Europe/Moscow");
    private static final Map<String, String> WINDOW = Map.of("from", "2026-12-03T00:00:00+03:00",
                                                           "until", "2026-12-06T00:00:00+03:00");
    private static final Map<String, String> CREATE = Map.of("title", "Тест, проверка; запись",
                                                           "start", "2026-12-04T11:00:00+03:00",
                                                           "end", "2026-12-04T11:30:00+03:00");
    private static final String PUBLIC_ICS = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//ErrandLoomAgent//Test//EN
            BEGIN:VEVENT
            UID:training
            DTSTAMP:20261101T080000Z
            DTSTART;VALUE=DATE:20261202
            DTEND;VALUE=DATE:20261204
            SUMMARY:Сборы
            END:VEVENT
            BEGIN:VEVENT
            UID:class
            DTSTAMP:20261101T080000Z
            DTSTART;TZID=Europe/Moscow:20261201T100000
            DURATION:PT1H
            RRULE:FREQ=DAILY;COUNT=5
            EXDATE;TZID=Europe/Moscow:20261203T100000
            SUMMARY:Лекция
            END:VEVENT
            BEGIN:VEVENT
            UID:class
            DTSTAMP:20261101T080000Z
            RECURRENCE-ID;TZID=Europe/Moscow:20261204T100000
            DTSTART;TZID=Europe/Moscow:20261204T103000
            DTEND;TZID=Europe/Moscow:20261204T113000
            SUMMARY:Лекция перенесена
            END:VEVENT
            BEGIN:VEVENT
            UID:century
            DTSTAMP:20261101T080000Z
            DTSTART:20261204T110000Z
            RRULE:FREQ=SECONDLY
            SUMMARY:Слишком частый повтор
            END:VEVENT
            END:VCALENDAR
            """;

    private HttpServer server;
    private URI base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsExternalFeedWithoutCredentialsAndExpandsOrdinaryRecurrences() throws IOException {
        var credentials = new AtomicReference<String>();
        server.createContext("/sport.ics", exchange -> {
            try (exchange) {
                credentials.set(exchange.getRequestHeaders().getFirst("Authorization"));
                send(exchange, 200, "text/calendar", PUBLIC_ICS);
            }
        });
        try (var http = new ServiceHttp()) {
            Tool tool = new PublicCalendar(http, base.resolve("sport.ics"), ZONE).tool();
            var result = JSON.readTree(tool.execute(WINDOW));
            assertNull(credentials.get());
            assertEquals(1, result.path("skipped").asInt());
            var events = result.path("events");
            assertEquals(3, events.size(), result::toString);
            assertEquals("Сборы", events.get(0).path("title").asText());
            assertEquals("2026-12-02", events.get(0).path("start").asText());
            assertTrue(events.get(0).path("all_day").asBoolean());
            assertEquals("Лекция перенесена", events.get(1).path("title").asText());
            assertEquals("2026-12-04T10:30+03:00", events.get(1).path("start").asText());
            assertEquals("2026-12-05T10:00+03:00", events.get(2).path("start").asText());
        }
    }

    @Test
    void createsAnEventAfterApprovalAndReadsItThroughCalDav() throws IOException {
        var stored = new AtomicReference<String>();
        var requests = new CopyOnWriteArrayList<Request>();
        server.createContext("/private/", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        exchange.getRequestHeaders().getFirst("If-None-Match"), body));
                if (exchange.getRequestMethod().equals("PUT")) {
                    if (stored.compareAndSet(null, body)) {
                        exchange.sendResponseHeaders(201, -1);
                    } else {
                        exchange.sendResponseHeaders(412, -1);
                    }
                } else {
                    send(exchange, 207, "application/xml", """
                            <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                              <D:response><D:propstat><D:prop><C:calendar-data><![CDATA[%s]]></C:calendar-data></D:prop>
                                <D:status>HTTP/1.1 200 OK</D:status>
                              </D:propstat></D:response>
                            </D:multistatus>
                            """.formatted(stored.get()));
                }
            }
        });
        var approved = new ArrayList<String>();
        try (var http = new ServiceHttp()) {
            var denied = new CalDavCalendar(http, base.resolve("private/"), "u", "p", ZONE, (a, d) -> false).tools();
            assertThrows(Tool.Rejected.class, () -> denied.get(1).execute(CREATE));
            assertTrue(requests.isEmpty());

            var tools = new CalDavCalendar(http, base.resolve("private/"), "u", "p", ZONE,
                    (action, details) -> approved.addAll(details)).tools();
            var created = JSON.readTree(tools.get(1).execute(CREATE));
            assertTrue(approved.contains(CREATE.get("title")));
            var result = JSON.readTree(tools.getFirst().execute(WINDOW)).path("events");
            assertEquals(1, result.size());
            assertEquals(CREATE.get("title"), result.get(0).path("title").asText());
            assertEquals("2026-12-04T11:30+03:00", result.get(0).path("end").asText());

            assertEquals("*", requests.getFirst().ifNoneMatch());
            assertEquals("Basic dTpw", requests.getFirst().auth());
            assertEquals("/private/" + created.path("id").asText() + ".ics", requests.getFirst().path());
            assertEquals("REPORT", requests.get(1).method());
            assertTrue(requests.get(1).body().contains("20261202T210000Z"));
            assertTrue(requests.get(1).body().contains("C:expand"));
            assertFalse(stored.get().contains("ATTENDEE"));
            assertThrows(Tool.Rejected.class, () -> tools.get(1).execute(CREATE));
            assertEquals(requests.getFirst().path(), requests.getLast().path());
        }
    }

    @Test
    void rejectsUnsupportedPeriodsBeforeCallingTheServer() throws IOException {
        try (var http = new ServiceHttp()) {
            var tool = new PublicCalendar(http, base.resolve("fixture.ics"), ZONE).tool();
            var error = assertThrows(Tool.Rejected.class, () -> tool.execute(Map.of(
                    "from", "2026-01-01T00:00:00Z", "until", "2027-01-01T00:00:00Z")));
            assertTrue(error.getMessage().contains("31 дня"));
        }
    }

    private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private record Request(String method, String path, String auth, String ifNoneMatch, String body) {}
}
