package com.errandloom.agent.tools.assist;

import com.errandloom.agent.core.Tool;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.UUID;

public final class ToolInput {
    private ToolInput() {}

    public static String text(String value, int maxBytes, String label) throws Tool.Rejected {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty() || text.getBytes(StandardCharsets.UTF_8).length > maxBytes
                || text.codePoints().anyMatch(ToolInput::isInvisible)) {
            throw new Tool.Rejected("Укажи " + label + " одной строкой объёмом до " + maxBytes + " байт.");
        }
        return text;
    }

    public static OffsetDateTime dateTime(String value) throws Tool.Rejected {
        try {
            var date = OffsetDateTime.parse(text(value, 40, "дату и время"));
            if (date.getYear() >= 1900 && date.getYear() <= 9999) {
                return date;
            }
        } catch (DateTimeParseException ignored) {
            // Report the format without echoing the argument.
        }
        throw new Tool.Rejected("Укажи дату и время по ISO 8601 со смещением, например 2026-12-06T09:00:00+03:00.");
    }

    public static UUID uuid(String text) throws Tool.Rejected {
        try {
            if (text != null) {
                UUID id = UUID.fromString(text);
                if (id.toString().equalsIgnoreCase(text)) {
                    return id;
                }
            }
        } catch (IllegalArgumentException ignored) {
            // Report only the expected format.
        }
        throw new Tool.Rejected("Укажи идентификатор UUID.");
    }

    public static String displayText(String value, int maxCodePoints) {
        var text = new StringBuilder();
        value.codePoints().limit(maxCodePoints)
                .forEach(cp -> text.appendCodePoint(isInvisible(cp) ? ' ' : cp));
        return text.toString().strip();
    }

    private static boolean isInvisible(int cp) {
        return switch (Character.getType(cp)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE,
                 Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
            default -> false;
        };
    }
}
