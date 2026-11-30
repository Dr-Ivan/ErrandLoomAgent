package com.errandloom.agent.tools.shell;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.sandbox.ShellExecutor;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;

public final class RunShellTool implements Tool {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Definition DEFINITION = new Definition(
            "run_shell",
            "Выполнить команду в одноразовом контейнере с рабочей папкой только для чтения.",
            Map.of(
                    "shell", new Parameter("Оболочка: linux или powershell.", true),
                    "command", new Parameter("Команда или короткий сценарий для выбранной оболочки.", true)));

    private final ShellExecutor executor;

    public RunShellTool(ShellExecutor executor) {
        this.executor = executor;
    }

    @Override
    public Definition definition() {
        return DEFINITION;
    }

    @Override
    public String execute(Map<String, String> arguments) throws IOException {
        ShellExecutor.Shell shell = switch (arguments.get("shell")) {
            case "linux" -> ShellExecutor.Shell.LINUX;
            case "powershell" -> ShellExecutor.Shell.POWERSHELL;
            case null, default -> throw new Rejected("Укажи оболочку linux или powershell.");
        };
        try {
            return JSON.writeValueAsString(executor.execute(shell, arguments.get("command")));
        } catch (ShellExecutor.Failure exception) {
            throw new Rejected(exception.getMessage());
        }
    }
}
