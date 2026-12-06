package com.errandloom.agent.sandbox;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

public final class DockerSandbox implements ShellExecutor {
    static final String LABEL = "com.errandloom.sandbox=1";
    static final int OUTPUT_BYTES = 8 * 1024;
    private static final int MAX_COMMAND_BYTES = 16 * 1024;
    private static final Duration DOCKER_TIMEOUT = Duration.ofSeconds(15);
    private static final String EXIT_STATUS_FORMAT = "{{.State.Status}} {{.State.ExitCode}}{{if .State.Error}} error{{end}}";

    private final Path workspace;
    private final Duration commandTimeout;

    public DockerSandbox(Path workspace) {
        this(workspace, Duration.ofSeconds(15));
    }

    DockerSandbox(Path workspace, Duration commandTimeout) {
        this.workspace = workspace;
        this.commandTimeout = commandTimeout;
    }

    @Override
    public Result execute(Shell shell, String command) throws IOException {
        if (command == null || command.isBlank() || command.indexOf('\0') >= 0
                || command.length() > MAX_COMMAND_BYTES
                || command.getBytes(StandardCharsets.UTF_8).length > MAX_COMMAND_BYTES) {
            throw new Failure("Команда должна содержать от 1 до 16 КиБ текста без нулевых байтов.");
        }

        var image = switch (shell) {
            case LINUX -> new Image("errandloom-sandbox-linux:1", "command.sh");
            case POWERSHELL -> new Image("errandloom-sandbox-powershell:1", "command.ps1");
        };
        try (var input = new SandboxInput(); var container = new CommandContainer()) {
            Path payload;
            try {
                payload = input.prepare(workspace, image.scriptName(), command.replace("\r\n", "\n"));
            } catch (IOException exception) {
                throw new Failure("Не удалось подготовить снимок рабочей папки для песочницы.", exception);
            }
            container.create(image, payload);
            return container.execute(commandTimeout);
        }
    }

    private record Image(String name, String scriptName) {}

    private static final class CommandContainer implements AutoCloseable {
        private final String name = "errandloom-shell-" + UUID.randomUUID();
        private boolean creationAttempted;

        void create(Image image, Path payload) throws IOException {
            creationAttempted = true;
            String source = "source=" + payload;
            if (source.contains(",") || source.contains("\"")) {
                source = "\"" + source.replace("\"", "\"\"") + "\"";
            }
            var created = invoke(List.of("container", "create",
                    "--name", name,
                    "--label", LABEL,
                    "--pull", "never",
                    "--network", "none",
                    "--read-only",
                    "--tmpfs", "/tmp:rw,nosuid,nodev,noexec,size=16m,mode=1777",
                    "--user", "65532:65532",
                    "--cap-drop", "ALL",
                    "--security-opt", "no-new-privileges=true",
                    "--memory", "256m",
                    "--memory-swap", "256m",
                    "--cpus", "1",
                    "--pids-limit", "64",
                    "--log-driver", "none",
                    "--init",
                    "--mount", "type=bind," + source + ",target=/sandbox,readonly",
                    "--workdir", "/sandbox/workspace",
                    image.name()), DOCKER_TIMEOUT);
            if (!created.succeeded()) {
                throw new Failure("Не удалось создать песочницу. Проверь Docker и локальный образ " + image.name() + ".");
            }
        }

        Result execute(Duration timeout) throws IOException {
            var output = invoke(List.of("container", "start", "--attach", name), timeout);
            if (output.timedOut()) {
                return new Result(null, "", "", true, false);
            }

            var state = invoke(List.of("container", "inspect", "--format", EXIT_STATUS_FORMAT, name), DOCKER_TIMEOUT);
            String status = state.stdout().text().strip();
            if (!state.succeeded() || !status.matches("exited [0-9]{1,3}")) {
                throw new Failure("Docker не вернул код завершения команды в песочнице.");
            }
            int exitCode = Integer.parseInt(status.substring("exited ".length()));
            if (output.exitCode() != 0 && output.exitCode() != exitCode) {
                throw new Failure("Docker прервал получение результата команды.");
            }
            return new Result(exitCode, output.stdout().text(), output.stderr().text(),
                    false, output.stdout().truncated() || output.stderr().truncated());
        }

        private static DockerProcess.Execution invoke(List<String> arguments, Duration timeout) throws IOException {
            try {
                return DockerProcess.run(arguments, timeout, OUTPUT_BYTES);
            } catch (IOException exception) {
                throw new Failure("Не удалось выполнить вызов Docker для песочницы.", exception);
            }
        }

        @Override
        public void close() throws IOException {
            if (!creationAttempted) {
                return;
            }
            boolean interrupted = Thread.interrupted();
            try {
                var removed = invoke(List.of("container", "rm", "--force", "--volumes", name), DOCKER_TIMEOUT);
                if (!removed.succeeded() && !removed.stderr().text().contains("No such container: " + name)) {
                    throw new Failure("Не удалось удалить контейнер песочницы " + name + ".");
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
