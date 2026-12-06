package com.errandloom.agent.tools.reminder;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.UUID;

record Reminder(UUID id, String message, Instant due, Repeat repeat, LocalTime localTime, ZoneId zone) {
    Instant nextAfter(Instant now) {
        int days = repeat.days;
        var date = due.atZone(zone).toLocalDate();
        long elapsed = ChronoUnit.DAYS.between(date, now.atZone(zone).toLocalDate());
        var next = date.plusDays(Math.max(1, elapsed / days) * days);
        var occurrence = next.atTime(localTime).atZone(zone).toInstant();
        return occurrence.isAfter(now) ? occurrence : next.plusDays(days).atTime(localTime).atZone(zone).toInstant();
    }

    enum Repeat {
        ONCE(0), DAILY(1), WEEKLY(7);

        private final int days;

        Repeat(int days) {
            this.days = days;
        }

        static Repeat parse(String value) {
            return valueOf(value.toUpperCase(Locale.ROOT));
        }

        String setting() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
