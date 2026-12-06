package com.errandloom.agent.tools.assist;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.storage.AgentDatabase;
import com.errandloom.agent.tools.calendar.CalDavCalendar;
import com.errandloom.agent.tools.calendar.PublicCalendar;
import com.errandloom.agent.tools.reminder.ReminderTools;
import com.errandloom.agent.tools.search.YandexWebSearch;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class AppliedTools implements AutoCloseable {
    private static final JsonMapper JSON = new JsonMapper();
    private final ServiceHttp http;
    private final List<Tool> tools;

    private AppliedTools(ServiceHttp http, List<Tool> tools) {
        this.http = http;
        this.tools = List.copyOf(tools);
    }

    public static AppliedTools fromEnvironment(Path workspace, ActionTool.Confirmation confirmation) throws IOException {
        var env = System.getenv();
        Clock clock = Clock.system(zone(env));
        var http = new ServiceHttp();
        try {
            var registered = new ArrayList<Tool>();
            registered.add(new ActionTool(new Tool.Definition("current_time",
                    "Текущее время и часовой пояс для расчёта относительных дат."), args ->
                            JSON.writeValueAsString(JSON.createObjectNode()
                                    .put("now", OffsetDateTime.now(clock).toString())
                                    .put("zone", clock.getZone().getId()))));
            if (present(env, "ERRANDLOOM_SEARCH_API_KEY") || present(env, "ERRANDLOOM_SEARCH_FOLDER_ID")) {
                registered.add(new YandexWebSearch(http, required(env, "ERRANDLOOM_SEARCH_FOLDER_ID"),
                        required(env, "ERRANDLOOM_SEARCH_API_KEY")).tool());
            }
            if (present(env, "ERRANDLOOM_CALDAV_URL") || present(env, "ERRANDLOOM_CALDAV_USER")
                    || present(env, "ERRANDLOOM_CALDAV_PASSWORD")) {
                var calendar = ServiceHttp.configuredHttps(required(env, "ERRANDLOOM_CALDAV_URL"), "ERRANDLOOM_CALDAV_URL");
                registered.addAll(new CalDavCalendar(http, calendar, required(env, "ERRANDLOOM_CALDAV_USER"),
                        required(env, "ERRANDLOOM_CALDAV_PASSWORD"), clock.getZone(), confirmation).tools());
            }
            if (present(env, "ERRANDLOOM_PUBLIC_ICS_URL")) {
                var feed = ServiceHttp.configuredHttps(required(env, "ERRANDLOOM_PUBLIC_ICS_URL"), "ERRANDLOOM_PUBLIC_ICS_URL");
                registered.add(new PublicCalendar(http, feed, clock.getZone()).tool());
            }
            if (present(env, "ERRANDLOOM_DB_PASSWORD")) {
                Path root = workspace.toRealPath();
                if (!Files.isDirectory(root)) {
                    throw new IOException("Для напоминаний укажи рабочую папку.");
                }
                registered.addAll(new ReminderTools(AgentDatabase.fromEnvironment(), root.toString(), clock, confirmation).tools());
            }
            return new AppliedTools(http, registered);
        } catch (IOException | RuntimeException exception) {
            http.close();
            throw exception;
        }
    }

    public List<Tool> tools() {
        return tools;
    }

    @Override
    public void close() {
        http.close();
    }

    private static ZoneId zone(Map<String, String> env) {
        if (!present(env, "ERRANDLOOM_CALENDAR_ZONE")) {
            return ZoneId.systemDefault();
        }
        try {
            return ZoneId.of(required(env, "ERRANDLOOM_CALENDAR_ZONE"));
        } catch (DateTimeException exception) {
            throw new IllegalStateException("Укажи IANA-часовой пояс в ERRANDLOOM_CALENDAR_ZONE, например Europe/Moscow.");
        }
    }

    private static boolean present(Map<String, String> env, String name) {
        return env.get(name) != null && !env.get(name).isBlank();
    }

    private static String required(Map<String, String> env, String name) {
        if (!present(env, name)) {
            throw new IllegalStateException("Укажи переменную окружения " + name + ".");
        }
        return env.get(name);
    }
}
