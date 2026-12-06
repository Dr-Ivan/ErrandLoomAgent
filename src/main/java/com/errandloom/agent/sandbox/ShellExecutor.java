package com.errandloom.agent.sandbox;

import java.io.IOException;

@FunctionalInterface
public interface ShellExecutor {
    Result execute(Shell shell, String command) throws IOException;

    enum Shell { LINUX, POWERSHELL }

    record Result(Integer exitCode, String stdout, String stderr, boolean timedOut, boolean outputTruncated) {}

    final class Failure extends IOException {
        Failure(String message) {
            super(message);
        }

        Failure(String message, IOException cause) {
            super(message, cause);
        }
    }
}
