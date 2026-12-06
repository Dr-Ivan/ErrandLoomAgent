package com.errandloom.agent.tools.search;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.tools.assist.ActionTool;
import com.errandloom.agent.tools.assist.ServiceHttp;
import com.errandloom.agent.tools.assist.ServiceXml;
import com.errandloom.agent.tools.assist.ToolInput;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.w3c.dom.Element;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.HashSet;
import java.util.Map;

public final class YandexWebSearch {
    private static final URI ENDPOINT = URI.create("https://searchapi.api.cloud.yandex.net/v2/web/search");
    private static final JsonMapper JSON = new JsonMapper();
    private static final int LIMIT = 5;
    private static final String SERVICE = "Yandex Search API";

    private final ServiceHttp http;
    private final URI endpoint;
    private final String folder;
    private final String key;

    public YandexWebSearch(ServiceHttp http, String folder, String key) {
        this(http, ENDPOINT, folder, key);
    }

    YandexWebSearch(ServiceHttp http, URI endpoint, String folder, String key) {
        if (!folder.matches("[a-zA-Z0-9_-]{1,50}") || !key.matches("[!-~]{1,512}")) {
            throw new IllegalStateException("Проверь ERRANDLOOM_SEARCH_FOLDER_ID и ERRANDLOOM_SEARCH_API_KEY.");
        }
        this.http = http;
        this.endpoint = endpoint;
        this.folder = folder;
        this.key = key;
    }

    public Tool tool() {
        return new ActionTool(new Tool.Definition("web_search",
                "Поиск открытой информации в интернете. Возвращает заголовки, ссылки и сниппеты.",
                Map.of("query", new Tool.Parameter("Краткий поисковый запрос без секретов и личных данных.", true))),
                args -> search(ToolInput.text(args.get("query"), 400, "поисковый запрос")));
    }

    private String search(String query) throws IOException {
        var body = JSON.createObjectNode().put("folderId", folder).put("responseFormat", "FORMAT_XML")
                .put("maxPassages", "1");
        body.putObject("query").put("queryText", query).put("searchType", "SEARCH_TYPE_RU")
                .put("familyMode", "FAMILY_MODE_MODERATE");
        body.putObject("groupSpec").put("groupMode", "GROUP_MODE_FLAT")
                .put("groupsOnPage", Integer.toString(LIMIT)).put("docsInGroup", "1");
        var request = HttpRequest.newBuilder(endpoint)
                .header("Authorization", "Api-Key " + key)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)))
                .build();
        return parseResponse(http.send(request, SERVICE, 200));
    }

    private static String parseResponse(byte[] response) throws IOException {
        var output = JSON.createObjectNode();
        var results = output.putArray("results");
        var json = JSON.readTree(response);
        if (json == null || !json.path("rawData").isTextual()) {
            throw new Tool.Rejected("Yandex Search API не вернул поисковую выдачу.");
        }
        var search = ServiceXml.read(json.path("rawData").binaryValue()).getDocumentElement();
        if (!"yandexsearch".equals(search.getLocalName())) {
            throw new Tool.Rejected("Yandex Search API вернул неожиданный формат выдачи.");
        }
        var errors = search.getElementsByTagName("error");
        if (errors.getLength() > 0) {
            if ("15".equals(((Element) errors.item(0)).getAttribute("code"))) {
                return JSON.writeValueAsString(output);
            }
            throw new Tool.Rejected("Yandex Search API вернул ошибку поисковой выдачи.");
        }
        var seen = new HashSet<String>();
        var docs = search.getElementsByTagName("doc");
        for (int i = 0; i < docs.getLength() && results.size() < LIMIT; i++) {
            var doc = (Element) docs.item(i);
            String url = safeLink(first(doc, "url"));
            if (url == null || !seen.add(url)) {
                continue;
            }
            results.addObject().put("url", url)
                    .put("title", ToolInput.displayText(first(doc, "title"), 120))
                    .put("snippet", ToolInput.displayText(first(doc, "passage"), 180));
        }
        return JSON.writeValueAsString(output);
    }

    private static String first(Element doc, String tag) {
        var child = doc.getElementsByTagName(tag).item(0);
        return child == null ? "" : child.getTextContent();
    }

    private static String safeLink(String value) {
        try {
            URI link = URI.create(value.strip());
            if (link.getHost() != null && link.getUserInfo() == null
                    && ("https".equalsIgnoreCase(link.getScheme()) || "http".equalsIgnoreCase(link.getScheme()))) {
                String url = link.toASCIIString();
                return url.length() <= 320 ? url : null;
            }
        } catch (IllegalArgumentException ignored) {
            // A malformed result link does not invalidate the other hits.
        }
        return null;
    }
}
