package com.errandloom.agent.tools.reminder;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.storage.AgentDatabase;
import com.errandloom.agent.tools.assist.ActionTool;
import com.errandloom.agent.tools.assist.ToolInput;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ReminderTools {
    private static final JsonMapper JSON = new JsonMapper();
    private static final int LIST_LIMIT = 12;

    private final ReminderStore store;
    private final Clock clock;
    private final ActionTool.Confirmation confirmation;

    public ReminderTools(AgentDatabase database, String workspace, Clock clock, ActionTool.Confirmation confirmation) {
        store = new ReminderStore(database, workspace);
        this.clock = clock;
        this.confirmation = confirmation;
    }

    public List<Tool> tools() {
        return List.of(
                new ActionTool(new Tool.Definition("schedule_reminder", "Запланировать личное напоминание. Требует подтверждения.",
                        Map.of("message", new Tool.Parameter("Текст напоминания.", true),
                               "at", new Tool.Parameter("Первый срок, ISO 8601 со смещением.", true),
                               "repeat", new Tool.Parameter("once, daily или weekly. По умолчанию once.", false))), this::schedule),
                new ActionTool(new Tool.Definition("list_reminders", "Показать ближайшие ожидающие напоминания."),
                        args -> list()),
                new ActionTool(new Tool.Definition("cancel_reminder", "Отменить напоминание. Требует подтверждения.",
                        Map.of("id", new Tool.Parameter("UUID напоминания из списка.", true))), this::cancel));
    }

    private String schedule(Map<String, String> args) throws IOException {
        String text = ToolInput.text(args.get("message"), 512, "текст напоминания");
        var when = ToolInput.dateTime(args.get("at")).truncatedTo(ChronoUnit.SECONDS).atZoneSameInstant(clock.getZone());
        Reminder.Repeat repeat;
        try {
            repeat = Reminder.Repeat.parse(args.getOrDefault("repeat", "once"));
        } catch (IllegalArgumentException exception) {
            throw new Tool.Rejected("Укажи once, daily или weekly.");
        }
        var reminder = new Reminder(UUID.randomUUID(), text, when.toInstant(), repeat, when.toLocalTime(), when.getZone());
        checkFuture(reminder);
        if (!confirmation.approve("Запланировать напоминание", details(reminder))) {
            throw new Tool.Rejected("Владелец не подтвердил создание напоминания.");
        }
        checkFuture(reminder);
        return JSON.writeValueAsString(describe(store.insert(reminder)));
    }

    private String list() throws IOException {
        var pending = store.list(LIST_LIMIT + 1);
        var output = JSON.createObjectNode().put("has_more", pending.size() > LIST_LIMIT);
        var rows = output.putArray("reminders");
        pending.stream().limit(LIST_LIMIT).map(ReminderTools::describe).forEach(rows::add);
        return JSON.writeValueAsString(output);
    }

    private String cancel(Map<String, String> args) throws IOException {
        var id = ToolInput.uuid(args.get("id"));
        var reminder = store.find(id).orElseThrow(() -> new Tool.Rejected("Напоминание не найдено в этой папке."));
        if (!confirmation.approve("Отменить напоминание", details(reminder))) {
            throw new Tool.Rejected("Владелец не подтвердил отмену напоминания.");
        }
        if (!store.cancel(id)) {
            throw new Tool.Rejected("Напоминание уже завершено или отменено.");
        }
        return JSON.writeValueAsString(JSON.createObjectNode().put("cancelled", id.toString()));
    }

    private void checkFuture(Reminder reminder) throws Tool.Rejected {
        if (!reminder.due().isAfter(clock.instant())) {
            throw new Tool.Rejected("Время напоминания уже наступило. Укажи будущий срок.");
        }
    }

    private static ObjectNode describe(Reminder reminder) {
        return JSON.createObjectNode().put("id", reminder.id().toString()).put("message", reminder.message())
                .put("at", reminder.due().atZone(reminder.zone()).toOffsetDateTime().toString())
                .put("zone", reminder.zone().getId()).put("repeat", reminder.repeat().setting());
    }

    private static List<String> details(Reminder reminder) {
        return List.of(reminder.message(), reminder.due().atZone(reminder.zone()).toString(),
                "Повтор: " + reminder.repeat().setting(), "ID: " + reminder.id());
    }
}
