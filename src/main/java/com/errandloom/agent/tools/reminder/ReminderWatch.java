package com.errandloom.agent.tools.reminder;

import com.errandloom.agent.storage.AgentDatabase;
import com.errandloom.agent.tools.assist.ToolInput;

import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;

public final class ReminderWatch {
    private ReminderWatch() {}

    public static void run(AgentDatabase database, String workspace, PrintStream out) throws IOException {
        var store = new ReminderStore(database, workspace);
        var clock = Clock.systemUTC();
        out.println("Ожидаю напоминания для текущей рабочей папки. Для выхода нажми Ctrl+C.");
        while (!Thread.currentThread().isInterrupted()) {
            boolean delivered = store.deliverNext(clock.instant(), reminder -> {
                out.println("Напоминание " + reminder.id() + " · "
                        + reminder.due().atZone(reminder.zone()).toOffsetDateTime() + " · "
                        + ToolInput.displayText(reminder.message(), 512));
                if (out.checkError()) {
                    throw new IOException("Не удалось вывести напоминание.");
                }
            });
            if (!delivered) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
