package com.errandloom.agent.tools.calendar;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.tools.assist.ToolInput;
import com.fasterxml.jackson.databind.json.JsonMapper;
import net.fortuna.ical4j.data.CalendarBuilder;
import net.fortuna.ical4j.data.CalendarParserImpl;
import net.fortuna.ical4j.data.ContentHandlerContext;
import net.fortuna.ical4j.data.ParserException;
import net.fortuna.ical4j.model.Component;
import net.fortuna.ical4j.model.Parameter;
import net.fortuna.ical4j.model.ParameterFactory;
import net.fortuna.ical4j.model.Period;
import net.fortuna.ical4j.model.Property;
import net.fortuna.ical4j.model.TimeZoneRegistry;
import net.fortuna.ical4j.model.TimeZoneRegistryImpl;
import net.fortuna.ical4j.model.component.VEvent;
import net.fortuna.ical4j.model.parameter.TzId;
import net.fortuna.ical4j.model.property.DateProperty;
import net.fortuna.ical4j.model.property.DtEnd;
import net.fortuna.ical4j.model.property.RRule;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class CalendarAgenda {
    private static final JsonMapper JSON = new JsonMapper();
    private static final int LIMIT = 12;
    private static final TzId.Factory ZONE_FACTORY = new TzId.Factory() {
        @Override
        public TzId createParameter(String value) {
            return new CalendarZone(super.createParameter(value).getValue());
        }
    };

    private final CalendarWindow window;
    private final List<Entry> entries = new ArrayList<>();
    private int skipped;
    private int recurringSeries;

    CalendarAgenda(CalendarWindow window) {
        this.window = window;
    }

    void add(byte[] data) throws IOException {
        List<VEvent> events;
        try {
            var context = new ContentHandlerContext();
            var factories = context.getParameterFactorySupplier().get();
            var configured = context.withParameterFactorySupplier(() -> factories.stream()
                            .<ParameterFactory<?>>map(factory -> factory instanceof TzId.Factory ? ZONE_FACTORY : factory).toList())
                    .withIgnoredPropertyNames(List.of(Property.TZURL, Property.ATTACH, Property.DESCRIPTION, Property.ATTENDEE));
            var builder = new CalendarBuilder(new CalendarParserImpl(), configured, new TimeZoneRegistryImpl());
            events = builder.build(new ByteArrayInputStream(data)).getComponents(Component.VEVENT);
        } catch (ParserException | IOException | RuntimeException exception) {
            throw new Tool.Rejected("Источник вернул некорректный календарь iCalendar.");
        }
        Set<Occurrence> overrides = new HashSet<>();
        Set<String> rangedSeries = new HashSet<>();
        for (VEvent event : events) {
            var recurrence = event.<DateProperty<Temporal>>getProperty(Property.RECURRENCE_ID);
            if (recurrence.isEmpty()) {
                continue;
            }
            String uid = value(event, Property.UID);
            if (recurrence.get().getParameter(Parameter.RANGE).isPresent()) {
                rangedSeries.add(uid);
            }
            try {
                recurrence.map(DateProperty::getDate).ifPresent(start -> overrides.add(new Occurrence(uid, instant(start))));
            } catch (DateTimeException | IllegalArgumentException exception) {
                rangedSeries.add(uid);
            }
        }
        for (VEvent event : events) {
            if ("CANCELLED".equalsIgnoreCase(value(event, Property.STATUS))) {
                continue;
            }
            try {
                addEvent(event, overrides, rangedSeries);
            } catch (DateTimeException | IllegalArgumentException exception) {
                skipped++;
            }
        }
    }

    void skip() {
        skipped++;
    }

    String toJson(String source) throws IOException {
        entries.sort(Comparator.comparing(Entry::sortKey).thenComparing(Entry::title));
        var result = JSON.createObjectNode().put("source", source).put("zone", window.zone().getId())
                .put("has_more", entries.size() > LIMIT).put("skipped", skipped);
        var events = result.putArray("events");
        entries.stream().limit(LIMIT).forEach(entry -> events.addObject().put("title", entry.title())
                .put("start", entry.start()).put("end", entry.end()).put("all_day", entry.allDay()));
        return JSON.writeValueAsString(result);
    }

    private void addEvent(VEvent event, Set<Occurrence> overrides, Set<String> rangedSeries) {
        Temporal start = event.<DateProperty<Temporal>>getProperty(Property.DTSTART).map(DateProperty::getDate)
                .orElseThrow(() -> new IllegalArgumentException("DTSTART"));
        String title = ToolInput.displayText(value(event, Property.SUMMARY), 140);
        boolean recurring = event.getProperty(Property.RRULE).isPresent() || event.getProperty(Property.RDATE).isPresent();
        if (!recurring) {
            Temporal end = event.<Temporal>getEndDate(false).map(DateProperty::getDate)
                    .orElseGet(() -> defaultEnd(event, start));
            include(title, start, end);
            return;
        }
        String uid = value(event, Property.UID);
        if (++recurringSeries > 128 || uid.isBlank() || rangedSeries.contains(uid) || !boundedRecurrence(event, start)) {
            skipped++;
            return;
        }
        if (start instanceof LocalDate && event.getProperty(Property.DTEND).isEmpty()
                && event.getProperty(Property.DURATION).isEmpty()) {
            event.add(new DtEnd<>(start.plus(1, ChronoUnit.DAYS)));
        }
        for (Period<Temporal> occurrence : event.<Temporal>calculateRecurrenceSet(period(start))) {
            if (!overrides.contains(new Occurrence(uid, instant(occurrence.getStart())))) {
                include(title, occurrence.getStart(), occurrence.getEnd());
            }
        }
    }

    private boolean boundedRecurrence(VEvent event, Temporal start) {
        var recurrenceId = event.getProperty(Property.RECURRENCE_ID);
        if (recurrenceId.isPresent() || event.getProperty(Property.EXRULE).isPresent()) {
            return false;
        }
        if (instant(start).isBefore(window.from().minus(Duration.ofDays(36_600)))) {
            return false;
        }
        for (RRule<?> rule : event.<RRule<?>>getProperties(Property.RRULE)) {
            var recur = rule.getRecur();
            switch (recur.getFrequency()) {
                case DAILY, WEEKLY, MONTHLY, YEARLY -> { }
                default -> { return false; }
            }
            if (recur.getCount() > 10_000 || recur.getInterval() > 1_000
                    || recur.getHourList().size() > 1 || recur.getMinuteList().size() > 1
                    || recur.getSecondList().size() > 1) {
                return false;
            }
        }
        return true;
    }

    private Period<? extends Temporal> period(Temporal seed) {
        var localFrom = window.from().atZone(window.zone());
        var localUntil = window.until().atZone(window.zone());
        return switch (seed) {
            case LocalDate ignored -> new Period<>(localFrom.toLocalDate(), localUntil.toLocalDate().plusDays(1));
            case LocalDateTime ignored -> new Period<>(localFrom.toLocalDateTime(), localUntil.toLocalDateTime());
            default -> new Period<>(window.from(), window.until());
        };
    }

    private void include(String title, Temporal start, Temporal end) {
        Instant first = instant(start);
        Instant last = instant(end);
        if (last.isBefore(first)) {
            skipped++;
        } else if (window.overlaps(first, last)) {
            entries.add(new Entry(title, displayed(start), displayed(end), start instanceof LocalDate, first));
        }
    }

    private String displayed(Temporal value) {
        return value instanceof LocalDate date ? date.toString()
                : instant(value).atZone(window.zone()).toOffsetDateTime().toString();
    }

    private Instant instant(Temporal date) {
        return switch (date) {
            case LocalDate local -> local.atStartOfDay(window.zone()).toInstant();
            case LocalDateTime local -> local.atZone(window.zone()).toInstant();
            default -> Instant.from(date);
        };
    }

    private static Temporal defaultEnd(VEvent event, Temporal start) {
        var duration = event.<net.fortuna.ical4j.model.property.Duration>getProperty(Property.DURATION);
        if (duration.isPresent()) {
            return start.plus(duration.get().getDuration());
        }
        return start instanceof LocalDate ? start.plus(1, ChronoUnit.DAYS) : start;
    }

    private static String value(VEvent event, String key) {
        return event.getProperty(key).map(Property::getValue).orElse("");
    }

    private static final class CalendarZone extends TzId {
        CalendarZone(String value) {
            super(value);
        }

        @Override
        public ZoneId toZoneId(TimeZoneRegistry registry) {
            if (registry != null && !registry.getZoneRules().isEmpty()) {
                try {
                    return registry.getZoneId(getValue());
                } catch (DateTimeException ignored) {
                    // This TZID has no definition embedded in the feed.
                }
            }
            return ZoneId.of(getValue(), TimeZoneRegistry.ZONE_ALIASES);
        }
    }

    private record Occurrence(String uid, Instant start) {}
    private record Entry(String title, String start, String end, boolean allDay, Instant sortKey) {}
}
