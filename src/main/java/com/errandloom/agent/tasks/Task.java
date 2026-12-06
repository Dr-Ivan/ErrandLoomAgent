package com.errandloom.agent.tasks;

import java.util.Locale;
import java.util.UUID;

public record Task(UUID id, UUID sessionId, String request, Status status, String outcome) {
    public String describe() {
        return "Поручение: " + id + "\nСессия: " + sessionId + "\nСтатус: " + status.value()
                + (outcome == null ? "" : "\n" + outcome);
    }

    public enum Status {
        QUEUED, RUNNING, SUCCEEDED, FAILED;

        static Status parse(String value) {
            return valueOf(value.toUpperCase(Locale.ROOT));
        }

        public String value() {
            return name().toLowerCase(Locale.ROOT);
        }

        public boolean finished() {
            return this == SUCCEEDED || this == FAILED;
        }
    }
}
