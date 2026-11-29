package com.errandloom.agent.cli;

import com.errandloom.agent.tools.files.EditApproval;
import com.fasterxml.jackson.core.io.JsonStringEncoder;

import java.io.Console;
import java.util.Locale;

final class ConsoleEditApproval implements EditApproval {
    private final Console terminal;

    ConsoleEditApproval(Console terminal) {
        this.terminal = terminal;
    }

    @Override
    public boolean confirm(Preview preview) {
        if (terminal == null || !terminal.isTerminal()) {
            System.out.println("Правка требует подтверждения в интерактивном терминале.");
            return false;
        }

        terminal.printf("%nФайл %s, строка %d%n", quote(preview.path()), preview.line());
        terminal.printf("- %s%n+ %s%n", quote(preview.oldText()), quote(preview.newText()));
        String decision = terminal.readLine("Применить эту правку? Введи «да»: ");
        return decision != null && decision.strip().equalsIgnoreCase("да");
    }

    static String quote(String text) {
        String escaped = new String(JsonStringEncoder.getInstance().quoteAsString(text));
        var output = new StringBuilder("\"");
        escaped.codePoints().forEach(codePoint -> {
            int type = Character.getType(codePoint);
            if (type == Character.CONTROL || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                for (char unit : Character.toChars(codePoint)) {
                    output.append(String.format(Locale.ROOT, "\\u%04X", (int) unit));
                }
            } else {
                output.appendCodePoint(codePoint);
            }
        });
        return output.append('"').toString();
    }
}
