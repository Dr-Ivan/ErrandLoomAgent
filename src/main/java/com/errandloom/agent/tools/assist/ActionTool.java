package com.errandloom.agent.tools.assist;

import com.errandloom.agent.core.Tool;

import java.io.IOException;
import java.util.List;
import java.util.Map;

public record ActionTool(Definition definition, Operation operation) implements Tool {
    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        return operation.execute(arguments);
    }

    @FunctionalInterface
    public interface Operation {
        String execute(Map<String, String> arguments) throws IOException;
    }

    @FunctionalInterface
    public interface Confirmation {
        boolean approve(String action, List<String> details);
    }
}
