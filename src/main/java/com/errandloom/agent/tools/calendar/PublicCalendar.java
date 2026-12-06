package com.errandloom.agent.tools.calendar;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.tools.assist.ActionTool;
import com.errandloom.agent.tools.assist.ServiceHttp;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.ZoneId;

public final class PublicCalendar {
    private final ServiceHttp http;
    private final URI feed;
    private final ZoneId zone;

    public PublicCalendar(ServiceHttp http, URI feed, ZoneId zone) {
        this.http = http;
        this.feed = feed;
        this.zone = zone;
    }

    public Tool tool() {
        return new ActionTool(new Tool.Definition("external_calendar_list",
                "Прочитать события из настроенной внешней подписки iCalendar.", CalendarWindow.PARAMETERS), args -> {
            var agenda = new CalendarAgenda(CalendarWindow.from(args, zone));
            var request = HttpRequest.newBuilder(feed).header("Accept", "text/calendar").GET().build();
            agenda.add(http.send(request, "Внешний календарь", 200));
            return agenda.toJson("external");
        });
    }
}
