package com.errandloom.agent.gateway;


import com.errandloom.agent.core.Message;
import com.errandloom.agent.core.ModelGateway;
import com.errandloom.agent.core.Tool;

import java.util.List;
import java.util.Map;

public final class DemoModelGateway implements ModelGateway {
    @Override
    public Message.Assistant complete(List<Message> history, List<Tool.Definition> tools) {
        return switch (history.getLast()) {
            case Message.User user when user.text().strip().equalsIgnoreCase("Покажи файлы") ->
                    new Message.ToolCall("demo-1", "list_directory", Map.of());
            case Message.User user -> new Message.Answer("Для демо введи «Покажи файлы».");
            case Message.ToolResult result -> {
                String heading = result.successful() ? "Содержимое рабочей папки" : "Ошибка инструмента";
                yield new Message.Answer(heading + "\n" + result.text());
            }
            default -> throw new IllegalStateException("Демо ожидало запрос владельца или результат инструмента.");
        };
    }
}