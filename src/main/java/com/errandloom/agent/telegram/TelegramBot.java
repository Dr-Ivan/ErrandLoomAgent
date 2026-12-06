package com.errandloom.agent.telegram;

import com.errandloom.agent.storage.AgentDatabase;
import com.errandloom.agent.tasks.TaskStore.TelegramAddress;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.sql.SQLException;

public final class TelegramBot {
    private final AgentDatabase database;
    private final String workspace;
    private final long owner;
    private final TelegramApi api;

    TelegramBot(AgentDatabase database, String workspace, long owner, TelegramApi api) {
        this.database = database;
        this.workspace = workspace;
        this.owner = owner;
        this.api = api;
    }

    public static void runFromEnvironment(AgentDatabase database, String workspace) throws IOException {
        String token = System.getenv("ERRANDLOOM_TELEGRAM_BOT_TOKEN");
        if (token == null || !token.matches("[0-9]{1,20}:[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalStateException("Укажи корректный ERRANDLOOM_TELEGRAM_BOT_TOKEN.");
        }
        long owner;
        try {
            owner = Long.parseLong(System.getenv("ERRANDLOOM_TELEGRAM_OWNER_ID"));
        } catch (NumberFormatException exception) {
            throw invalidOwner();
        }
        if (owner <= 0) {
            throw invalidOwner();
        }
        try (var api = new TelegramApi(token)) {
            new TelegramBot(database, workspace, owner, api).run();
        }
    }

    void run() throws IOException {
        var store = new TelegramStore(database, workspace, new TelegramAddress(api.botId(), owner));
        try (var lock = store.openPolling()) {
            System.out.println("Telegram подключён. Для выхода нажми Ctrl+C.");
            Long offset = null;
            while (!Thread.currentThread().isInterrupted()) {
                if (!lock.isValid(2)) {
                    throw new IOException("Разорвано соединение, удерживающее блокировку Telegram.");
                }
                try {
                    deliver(store);
                    var updates = api.updates(offset);
                    if (updates.isEmpty()) {
                        offset = null;
                    }
                    for (var update : updates) {
                        var id = update.path("update_id");
                        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() < 0
                                || id.longValue() == Long.MAX_VALUE) {
                            throw new IOException("Telegram вернул обновление без корректного идентификатора.");
                        }
                        var message = update.path("message");
                        if (isOwnerMessage(message)) {
                            store.accept(id.longValue(), message.path("text").textValue());
                        }
                        offset = id.longValue() + 1;
                    }
                } catch (TelegramApi.Failure exception) {
                    if (exception.code() == 401 || exception.code() == 404 || exception.code() == 409) {
                        throw exception;
                    }
                    pause(Math.max(2, exception.retryAfter()));
                } catch (IOException exception) {
                    if (!Thread.currentThread().isInterrupted()) {
                        System.err.println("Операция Telegram временно недоступна. Повторю подключение.");
                        pause(2);
                    }
                }
            }
        } catch (SQLException exception) {
            throw new IOException("Не удалось удержать блокировку процесса Telegram в PostgreSQL.");
        }
    }

    private boolean isOwnerMessage(JsonNode message) {
        var chat = message.path("chat");
        var sender = message.path("from").path("id");
        var chatId = chat.path("id");
        return sender.isIntegralNumber() && sender.canConvertToLong() && sender.longValue() == owner
                && chatId.isIntegralNumber() && chatId.canConvertToLong() && chatId.longValue() == owner
                && "private".equals(chat.path("type").asText())
                && message.path("text").isTextual() && !message.path("text").textValue().isBlank();
    }

    private void deliver(TelegramStore store) throws IOException {
        for (int sent = 0; sent < 8; sent++) {
            var pending = store.pending();
            if (pending.isEmpty()) {
                return;
            }
            var outgoing = pending.get();
            try {
                api.sendMessage(owner, outgoing.body());
            } catch (TelegramApi.Failure exception) {
                switch (exception.code()) {
                    case 400, 403 -> {
                        store.remove(outgoing.id());
                        System.err.println("Telegram отклонил доставку сообщения.");
                        continue;
                    }
                    case 401, 404, 409 -> throw exception;
                    default -> {
                        store.postpone(outgoing.id(), Math.max(5, exception.retryAfter()));
                        return;
                    }
                }
            } catch (IOException exception) {
                if (!Thread.currentThread().isInterrupted()) {
                    store.postpone(outgoing.id(), 5);
                }
                return;
            }
            store.remove(outgoing.id());
        }
    }

    private static void pause(int seconds) {
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static IllegalStateException invalidOwner() {
        return new IllegalStateException("Укажи положительный числовой ERRANDLOOM_TELEGRAM_OWNER_ID.");
    }
}
