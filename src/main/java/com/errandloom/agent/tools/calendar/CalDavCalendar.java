package com.errandloom.agent.tools.calendar;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.tools.assist.ActionTool;
import com.errandloom.agent.tools.assist.ServiceHttp;
import com.errandloom.agent.tools.assist.ServiceXml;
import com.errandloom.agent.tools.assist.ToolInput;
import com.fasterxml.jackson.databind.json.JsonMapper;
import net.fortuna.ical4j.data.CalendarOutputter;
import net.fortuna.ical4j.model.Calendar;
import net.fortuna.ical4j.model.ParameterList;
import net.fortuna.ical4j.model.component.VEvent;
import net.fortuna.ical4j.model.property.ProdId;
import net.fortuna.ical4j.model.property.Uid;
import net.fortuna.ical4j.model.property.Version;
import net.fortuna.ical4j.validate.ValidationException;
import org.w3c.dom.Element;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class CalDavCalendar {
    private static final String DAV = "DAV:";
    private static final String CALDAV = "urn:ietf:params:xml:ns:caldav";
    private static final String SERVICE = "Личный календарь";
    private static final JsonMapper JSON = new JsonMapper();
    private static final DateTimeFormatter CALDAV_TIME = DateTimeFormatter
            .ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final ServiceHttp http;
    private final URI calendar;
    private final String authorization;
    private final ZoneId zone;
    private final ActionTool.Confirmation confirmation;

    public CalDavCalendar(ServiceHttp http, URI calendar, String username, String password, ZoneId zone,
                          ActionTool.Confirmation confirmation) {
        if (!calendar.getRawPath().endsWith("/") || calendar.getRawQuery() != null) {
            throw new IllegalStateException("ERRANDLOOM_CALDAV_URL должен быть адресом коллекции календаря со слэшем в конце.");
        }
        if (username.contains(":") || username.chars().anyMatch(Character::isISOControl)
                || password.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalStateException("Проверь логин и пароль приложения CalDAV.");
        }
        this.http = http;
        this.calendar = calendar;
        this.authorization = "Basic " + Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.zone = zone;
        this.confirmation = confirmation;
    }

    public List<Tool> tools() {
        return List.of(
                new ActionTool(new Tool.Definition("personal_calendar_list", "Прочитать личный календарь.",
                        CalendarWindow.PARAMETERS), args -> list(CalendarWindow.from(args, zone))),
                new ActionTool(new Tool.Definition("personal_calendar_create",
                        "Создать встречу без приглашений в личном календаре. Требует подтверждения.",
                        Map.of("title", new Tool.Parameter("Заголовок события.", true),
                               "start", new Tool.Parameter("Начало события, ISO 8601 со смещением.", true),
                               "end", new Tool.Parameter("Конец события, ISO 8601 со смещением.", true))), this::create));
    }

    private String list(CalendarWindow window) throws IOException {
        String from = CALDAV_TIME.format(window.from());
        String until = CALDAV_TIME.format(window.until().plusNanos(999_999_999));
        String body = """
                <C:calendar-query xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
                  <D:prop><C:calendar-data><C:expand start="%s" end="%s"/></C:calendar-data></D:prop>
                  <C:filter><C:comp-filter name="VCALENDAR"><C:comp-filter name="VEVENT">
                    <C:time-range start="%s" end="%s"/>
                  </C:comp-filter></C:comp-filter></C:filter>
                </C:calendar-query>
                """.formatted(from, until, from, until);
        var request = HttpRequest.newBuilder(calendar)
                .header("Authorization", authorization)
                .header("Content-Type", "application/xml; charset=utf-8")
                .header("Depth", "1")
                .method("REPORT", HttpRequest.BodyPublishers.ofString(body))
                .build();
        var root = ServiceXml.read(http.send(request, SERVICE, 207)).getDocumentElement();
        if (!DAV.equals(root.getNamespaceURI()) || !"multistatus".equals(root.getLocalName())) {
            throw new Tool.Rejected("Личный календарь вернул неожиданный ответ CalDAV.");
        }
        var agenda = new CalendarAgenda(window);
        var properties = root.getElementsByTagNameNS(DAV, "propstat");
        for (int i = 0; i < properties.getLength(); i++) {
            var status = (Element) properties.item(i);
            var data = status.getElementsByTagNameNS(CALDAV, "calendar-data").item(0);
            if (data == null) {
                continue;
            }
            var httpStatus = status.getElementsByTagNameNS(DAV, "status").item(0);
            if (httpStatus == null || !httpStatus.getTextContent().strip().matches("HTTP/\\S+ 200(?: .*)?")) {
                agenda.skip();
            } else {
                agenda.add(data.getTextContent().strip().getBytes(StandardCharsets.UTF_8));
            }
        }
        return agenda.toJson("personal");
    }

    private String create(Map<String, String> args) throws IOException {
        String title = ToolInput.text(args.get("title"), 240, "заголовок события");
        var start = ToolInput.dateTime(args.get("start")).toInstant().truncatedTo(ChronoUnit.SECONDS);
        var end = ToolInput.dateTime(args.get("end")).toInstant().truncatedTo(ChronoUnit.SECONDS);
        if (!end.isAfter(start) || Duration.between(start, end).compareTo(Duration.ofDays(31)) > 0) {
            throw new Tool.Rejected("Конец события должен быть позже начала, длительность до 31 дня.");
        }
        var shownStart = start.atZone(zone).toOffsetDateTime();
        var shownEnd = end.atZone(zone).toOffsetDateTime();
        if (!confirmation.approve("Создать событие в личном календаре",
                List.of(calendar.getHost(), title, shownStart.toString(), shownEnd.toString()))) {
            throw new Tool.Rejected("Владелец не подтвердил создание события.");
        }
        UUID id = UUID.nameUUIDFromBytes((title + "\0" + start + "\0" + end).getBytes(StandardCharsets.UTF_8));
        var event = new VEvent(start, end, title);
        event.add(new Uid(id + "@errandloom.local"));
        var document = new Calendar();
        document.add(new Version(new ParameterList(), Version.VALUE_2_0));
        document.add(new ProdId("-//ErrandLoomAgent//Personal Calendar//EN"));
        document.add(event);
        var bytes = new ByteArrayOutputStream();
        try {
            new CalendarOutputter().output(document, bytes);
        } catch (ValidationException exception) {
            throw new Tool.Rejected("Не удалось сформировать событие iCalendar.");
        }
        var request = HttpRequest.newBuilder(calendar.resolve(id + ".ics"))
                .header("Authorization", authorization)
                .header("Content-Type", "text/calendar; charset=utf-8")
                .header("If-None-Match", "*")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes.toByteArray()))
                .build();
        http.send(request, SERVICE, 201, 204);
        return JSON.writeValueAsString(JSON.createObjectNode().put("id", id.toString()).put("title", title)
                .put("start", shownStart.toString()).put("end", shownEnd.toString()));
    }
}
