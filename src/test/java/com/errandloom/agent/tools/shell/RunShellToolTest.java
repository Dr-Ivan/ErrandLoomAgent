package com.errandloom.agent.tools.shell;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.sandbox.DockerSandbox;
import com.errandloom.agent.sandbox.ShellExecutor;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

class RunShellToolTest {
    @Test
    void dispatchesPowerShellAndPreservesNativeExitCode() throws IOException {
        var tool = new RunShellTool((shell, command) -> {
            assertEquals(ShellExecutor.Shell.POWERSHELL, shell);
            assertEquals("exit 7", command);
            return new ShellExecutor.Result(7, "out", "err", false, false);
        });

        String output = tool.execute(Map.of("shell", "powershell", "command", "exit 7"));
        var result = new JsonMapper().readTree(output);

        assertEquals(7, result.required("exitCode").asInt());
        assertEquals("out", result.required("stdout").asText());
        assertEquals("err", result.required("stderr").asText());
        assertFalse(result.required("timedOut").asBoolean());
    }

    @Test
    void rejectsUnknownShellBeforeExecution() {
        var tool = new RunShellTool((shell, command) -> fail("Исполнитель не должен вызываться."));
        assertThrows(Tool.Rejected.class, () -> tool.execute(Map.of("shell", "cmd", "command", "dir")));
    }

    @Test
    void rejectsBlankOversizedAndNulCommands() {
        var tool = new RunShellTool(new DockerSandbox(Path.of(".")));
        for (String invalid : new String[] {"  ", "a\0b", "я".repeat(9000)}) {
            var error = assertThrows(Tool.Rejected.class,
                    () -> tool.execute(Map.of("shell", "linux", "command", invalid)));
            assertEquals("Команда должна содержать от 1 до 16 КиБ текста без нулевых байтов.", error.getMessage());
        }
    }
}
