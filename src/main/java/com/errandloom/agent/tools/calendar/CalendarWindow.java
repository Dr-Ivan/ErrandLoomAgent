package com.errandloom.agent.tools.calendar;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.tools.assist.ToolInput;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;

record CalendarWindow(Instant from, Instant until, ZoneId zone) {
    static final Map<String, Tool.Parameter> PARAMETERS = Map.of(
            "from", new Tool.Parameter("Начало периода, ISO 8601 со смещением.", true),
            "until", new Tool.Parameter("Конец периода до 31 дня, ISO 8601 со смещением.", true));

    static CalendarWindow from(Map<String, String> args, ZoneId zone) throws Tool.Rejected {
        Instant from = ToolInput.dateTime(args.get("from")).toInstant();
        Instant until = ToolInput.dateTime(args.get("until")).toInstant();
        if (!until.isAfter(from) || Duration.between(from, until).compareTo(Duration.ofDays(31)) > 0) {
            throw new Tool.Rejected("Укажи период от начала до конца длительностью не более 31 дня.");
        }
        return new CalendarWindow(from, until, zone);
    }

    boolean overlaps(Instant start, Instant end) {
        return start.isBefore(until) && (end.isAfter(from) || start.equals(end) && !start.isBefore(from));
    }
}
