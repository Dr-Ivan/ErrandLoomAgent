package com.errandloom.agent.mcp;

import com.errandloom.agent.core.Tool;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.Set;

public final class GitHubMcp {
    private static final URI GITHUB_READONLY = URI.create("https://api.githubcopilot.com/mcp/readonly");
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");
    static final Tool.Definition READ_FILE = new Tool.Definition(
            "get_file_contents",
            "Прочитать текстовый файл в репозитории GitHub.",
            Map.of(
                    "owner", new Tool.Parameter("Владелец репозитория GitHub.", true),
                    "repo", new Tool.Parameter("Имя репозитория.", true),
                    "path", new Tool.Parameter("Путь к файлу от корня репозитория.", true),
                    "ref", new Tool.Parameter("Необязательная ссылка на ветку или тег.", false),
                    "sha", new Tool.Parameter("Необязательный хеш коммита.", false)));

    private GitHubMcp() {}

    public static McpConnection fromEnvironment() throws IOException {
        String endpoint = System.getenv("ERRANDLOOM_MCP_ENDPOINT");
        return open(endpoint, System.getenv("ERRANDLOOM_GITHUB_MCP_TOKEN"));
    }

    static McpConnection open(String configuredEndpoint, String gitHubToken) throws IOException {
        URI endpoint = endpoint(configuredEndpoint);
        Map<String, String> headers = Map.of();
        if (GITHUB_READONLY.equals(endpoint)) {
            if (gitHubToken == null || gitHubToken.isBlank()) {
                throw new IOException("Укажи переменную окружения ERRANDLOOM_GITHUB_MCP_TOKEN.");
            }
            String token = gitHubToken.strip();
            if (!token.matches("[A-Za-z0-9._~-]+")) {
                throw new IOException("ERRANDLOOM_GITHUB_MCP_TOKEN содержит недопустимые символы.");
            }
            headers = Map.of("Authorization", "Bearer " + token, "X-MCP-Tools", READ_FILE.name());
        }
        return McpConnection.open(endpoint, headers, READ_FILE);
    }

    private static URI endpoint(String configuredEndpoint) throws IOException {
        if (configuredEndpoint == null || configuredEndpoint.isBlank()) {
            return GITHUB_READONLY;
        }
        URI address;
        try {
            address = URI.create(configuredEndpoint.strip());
        } catch (IllegalArgumentException exception) {
            throw new IOException("Укажи корректный URI в ERRANDLOOM_MCP_ENDPOINT.");
        }
        String host = address.getHost();
        boolean loopback = host != null && LOOPBACK.stream().anyMatch(host::equalsIgnoreCase);
        boolean secure = "https".equalsIgnoreCase(address.getScheme());
        boolean local = loopback && "http".equalsIgnoreCase(address.getScheme());
        if (host == null || address.getPort() > 65535 || address.getRawUserInfo() != null || address.getRawQuery() != null
                || address.getRawFragment() != null || (!secure && !local)) {
            throw new IOException("Для MCP укажи HTTPS-адрес либо локальный HTTP-адрес.");
        }
        if (GITHUB_READONLY.getHost().equalsIgnoreCase(host) && !GITHUB_READONLY.equals(address)) {
            throw new IOException("Для сервера GitHub укажи адрес https://api.githubcopilot.com/mcp/readonly.");
        }
        return address;
    }
}
