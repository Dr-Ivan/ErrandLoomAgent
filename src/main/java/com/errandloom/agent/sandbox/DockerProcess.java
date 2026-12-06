package com.errandloom.agent.sandbox;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class DockerProcess {
    private DockerProcess() {}

    static Execution run(List<String> arguments, Duration timeout, int outputLimit) throws IOException {
        var command = new ArrayList<String>(arguments.size() + 1);
        command.add("docker");
        command.addAll(arguments);
        Process process = new ProcessBuilder(command).start();
        var stdout = new FutureTask<>(() -> capture(process.getInputStream(), outputLimit));
        var stderr = new FutureTask<>(() -> capture(process.getErrorStream(), outputLimit));
        try {
            Thread.startVirtualThread(stdout);
            Thread.startVirtualThread(stderr);
            process.getOutputStream().close();
            if (!process.waitFor(timeout)) {
                return new Execution(-1, true, Capture.EMPTY, Capture.EMPTY);
            }
            return new Execution(process.exitValue(), false,
                    stdout.get(2, TimeUnit.SECONDS), stderr.get(2, TimeUnit.SECONDS));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Ожидание Docker прервано.");
        } catch (ExecutionException | TimeoutException exception) {
            throw new IOException("Не удалось получить вывод Docker.", exception);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            stdout.cancel(true);
            stderr.cancel(true);
        }
    }

    private static Capture capture(InputStream stream, int limit) throws IOException {
        try (stream) {
            byte[] prefix = new byte[limit];
            byte[] block = new byte[4096];
            int size = 0;
            boolean truncated = false;
            int read;
            while ((read = stream.read(block)) != -1) {
                int kept = Math.min(read, limit - size);
                System.arraycopy(block, 0, prefix, size, kept);
                size += kept;
                truncated |= kept < read;
            }
            String text = new String(prefix, 0, size, StandardCharsets.UTF_8)
                    .replaceAll("[\\p{Cc}\\p{Cf}&&[^\\r\\n\\t]]", "?");
            return new Capture(text, truncated);
        }
    }

    record Capture(String text, boolean truncated) {
        private static final Capture EMPTY = new Capture("", false);
    }

    record Execution(int exitCode, boolean timedOut, Capture stdout, Capture stderr) {
        boolean succeeded() {
            return !timedOut && exitCode == 0;
        }
    }
}
