package com.errandloom.agent.sandbox;

import com.errandloom.agent.sandbox.ShellExecutor.Shell;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "ERRANDLOOM_DOCKER_TESTS", matches = "1")
class DockerSandboxIntegrationTest {
    @TempDir
    Path workspace;

    @Test
    void linuxRunsInWorkspaceAndReturnsBothStreamsAndExitCode() throws IOException {
        Files.writeString(workspace.resolve("заметка с пробелом.txt"), "привет");
        var result = new DockerSandbox(workspace).execute(Shell.LINUX, """
                pwd
                cat 'заметка с пробелом.txt'
                printf 'stderr' >&2
                exit 7
                """);

        assertEquals(7, result.exitCode());
        assertEquals("/sandbox/workspace\nпривет", result.stdout());
        assertEquals("stderr", result.stderr());
        assertFalse(result.timedOut());
    }

    @Test
    void powerShellSevenRunsUtf8ScriptAndReadsWorkspace() throws IOException {
        Files.writeString(workspace.resolve("заметка.txt"), "данные");
        var result = new DockerSandbox(workspace).execute(Shell.POWERSHELL, """
                Write-Output "PS=$($PSVersionTable.PSVersion)"
                Get-Location | Select-Object -ExpandProperty Path
                Write-Output 'Проверка'
                Get-Content -LiteralPath './заметка.txt'
                """);

        assertEquals(0, result.exitCode(), result.stderr());
        assertTrue(result.stdout().startsWith("PS=7."), result.stdout());
        assertTrue(result.stdout().contains("\n/sandbox/workspace\nПроверка\nданные\n"), result.stdout());
    }

    @Test
    void exposesOnlyReadOnlySnapshotAndIsolatedTemporarySpace() throws IOException {
        Files.writeString(workspace.resolve("keep.txt"), "original");
        Files.writeString(workspace.resolve(".env"), "fake");
        Files.createDirectory(workspace.resolve(".git"));
        var result = new DockerSandbox(workspace).execute(Shell.LINUX, """
                set -eu
                check() {
                    reason=$1
                    shift
                    if ! "$@"; then
                        printf '%s\\n' "$reason" >&2
                        exit 1
                    fi
                }
                check 'Unexpected UID' test "$(id -u)" = 65532
                active_links=$(ip link show | awk '/<(UP[,>]|[^>]*,UP[,>])/ { print $2 }')
                ipv4_routes=$(ip route show)
                ipv6_routes=$(ip -6 route show)
                check 'Unexpected active network interfaces' test "$active_links" = lo:
                check 'An IPv4 route is configured' test -z "$ipv4_routes"
                check 'An IPv6 default route is configured' test -z "$(printf '%s\\n' "$ipv6_routes" | grep '^default' || :)"
                check 'Privilege escalation is enabled' test "$(awk '/^NoNewPrivs:/ { print $2 }' /proc/self/status)" = 1
                check 'Unexpected Linux capabilities' test "$(awk '/^CapEff:/ { print $2 }' /proc/self/status)" = 0000000000000000
                check 'Docker socket is visible' test ! -e /var/run/docker.sock
                check 'Host environment is visible' test -z "$(printenv ERRANDLOOM_LLM_API_KEY 2>/dev/null || :)"
                check '.env is visible' test ! -e .env
                check '.git is visible' test ! -e .git
                check 'Workspace snapshot is unreadable' test "$(cat keep.txt)" = original
                if (printf 'changed' > keep.txt) 2>/dev/null; then exit 42; fi
                printf 'scratch' > /tmp/result
                cat /tmp/result
                """);

        assertEquals(0, result.exitCode(), result.stderr());
        assertEquals("scratch", result.stdout());
        assertEquals("original", Files.readString(workspace.resolve("keep.txt")));
    }

    @Test
    void drainsBothStreamsAfterReachingOutputLimit() throws IOException {
        var result = new DockerSandbox(workspace).execute(Shell.LINUX, """
                yes out | head -c 20000
                yes err | head -c 20000 >&2
                """);

        assertEquals(0, result.exitCode(), result.stderr());
        assertEquals(DockerSandbox.OUTPUT_BYTES, result.stdout().length());
        assertEquals(DockerSandbox.OUTPUT_BYTES, result.stderr().length());
        assertTrue(result.outputTruncated());
    }

    @Test
    void removesContainerAfterTimeout() throws IOException {
        String before = listSandboxContainers();

        var result = new DockerSandbox(workspace, Duration.ofSeconds(2)).execute(Shell.LINUX, "sleep 30");

        assertTrue(result.timedOut());
        assertNull(result.exitCode());
        assertEquals(before, listSandboxContainers());
    }

    private static String listSandboxContainers() throws IOException {
        var result = DockerProcess.run(
                List.of("container", "ls", "--all", "--quiet", "--filter", "label=" + DockerSandbox.LABEL),
                Duration.ofSeconds(15), DockerSandbox.OUTPUT_BYTES);
        assertTrue(result.succeeded(), result.stderr().text());
        return result.stdout().text();
    }
}
