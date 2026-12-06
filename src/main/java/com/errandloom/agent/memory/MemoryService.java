package com.errandloom.agent.memory;

import com.errandloom.agent.gateway.HttpModelGateway;
import com.errandloom.agent.observability.AgentTelemetry;
import io.opentelemetry.api.trace.SpanKind;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

public final class MemoryService {
    private static final int NOTE_BYTES = 2 * 1024;
    private static final int QUERY_BYTES = 4 * 1024;
    private final String workspace;
    private final PostgresMemory store;
    private final HttpModelGateway gateway;
    private final AgentTelemetry telemetry;

    public MemoryService(String workspace, PostgresMemory store, HttpModelGateway gateway, AgentTelemetry telemetry) {
        this.workspace = workspace;
        this.store = store;
        this.gateway = gateway;
        this.telemetry = telemetry;
    }

    public UUID remember(String text) throws IOException {
        return remember(text, null);
    }

    public UUID remember(String text, PostgresMemory.AfterWrite<UUID> afterWrite) throws IOException {
        String note = text.strip();
        if (note.isEmpty() || note.indexOf('\0') >= 0 || note.getBytes(StandardCharsets.UTF_8).length > NOTE_BYTES) {
            throw new IllegalArgumentException("Укажи текст записи объёмом до 2 КиБ.");
        }
        try (var operation = telemetry.start("memory.remember", SpanKind.INTERNAL)) {
            UUID id = store.remember(workspace, note, gateway.embed("yandex-memory-doc", note), afterWrite);
            operation.success();
            return id;
        }
    }

    public boolean forget(UUID id) throws IOException {
        return store.forget(workspace, id);
    }

    public boolean forget(UUID id, PostgresMemory.AfterWrite<Boolean> afterWrite) throws IOException {
        return store.forget(workspace, id, afterWrite);
    }

    List<String> recall(String text) throws IOException {
        try (var operation = telemetry.start("memory.lookup", SpanKind.INTERNAL)) {
            if (!store.hasEntries(workspace)) {
                operation.attribute("candidate_count", 0);
                operation.attribute("selected_count", 0);
                operation.success();
                return List.of();
            }
            var recall = store.similar(workspace, gateway.embed("yandex-memory-query", prefix(text, QUERY_BYTES)));
            operation.attribute("candidate_count", recall.candidates());
            operation.attribute("selected_count", recall.notes().size());
            operation.success();
            return recall.notes();
        }
    }

    static String prefix(String text, int limit) {
        int end = 0;
        int bytes = 0;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            int size = cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (bytes + size > limit) {
                break;
            }
            bytes += size;
            end += Character.charCount(cp);
        }
        return text.substring(0, end);
    }
}
