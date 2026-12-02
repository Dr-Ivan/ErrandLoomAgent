package com.errandloom.agent.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "ERRANDLOOM_MCP_LIVE_TEST", matches = "1")
class GitHubMcpLiveTest {
    @Test
    void readsOpenJdkReadmeFromTheOfficialGitHubServer() throws IOException {
        try (var connection = GitHubMcp.open(null, System.getenv("ERRANDLOOM_GITHUB_MCP_TOKEN"))) {
            String result = connection.tool().execute(Map.of("owner", "openjdk", "repo", "jdk", "path", "README.md"));
            assertTrue(result.contains("doc/building.md"));
        }
    }
}
