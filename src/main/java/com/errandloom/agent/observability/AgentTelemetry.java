package com.errandloom.agent.observability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class AgentTelemetry implements AutoCloseable {
    private static final String SERVICE = "errandloom-agent";
    private static final JsonMapper JSON = new JsonMapper();
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");
    private static final AgentTelemetry NOOP = new AgentTelemetry(null, OpenTelemetry.noop().getTracer(SERVICE), null);
    private static final SpanExporter LOG_ONLY = new SpanExporter() {
        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    };

    private final SdkTracerProvider provider;
    private final Tracer tracer;
    private final Consumer<String> sink;

    private AgentTelemetry(SdkTracerProvider provider, Tracer tracer, Consumer<String> sink) {
        this.provider = provider;
        this.tracer = tracer;
        this.sink = sink;
    }

    public static AgentTelemetry noop() {
        return NOOP;
    }

    public static AgentTelemetry fromEnvironment() {
        return create(System.getenv("ERRANDLOOM_OTLP_TRACES_ENDPOINT"), System.err::println);
    }

    public static AgentTelemetry create(String endpoint, Consumer<String> sink) {
        var resource = Resource.getDefault().merge(Resource.builder().put("service.name", SERVICE).build());
        var builder = SdkTracerProvider.builder().setResource(resource);
        if (endpoint != null && !endpoint.isBlank()) {
            var exporter = OtlpHttpSpanExporter.builder()
                    .setEndpoint(validatedEndpoint(endpoint).toString())
                    .setTimeout(Duration.ofSeconds(3))
                    .build();
            builder.addSpanProcessor(BatchSpanProcessor.builder(exporter).build());
        } else {
            // Create trace IDs for the JSON logs even when network export is disabled.
            builder.addSpanProcessor(SimpleSpanProcessor.create(LOG_ONLY));
        }
        var provider = builder.build();
        return new AgentTelemetry(provider, provider.get(SERVICE), sink);
    }

    private static URI validatedEndpoint(String endpoint) {
        URI uri;
        try {
            uri = URI.create(endpoint.strip());
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("Укажи корректный адрес OTLP в ERRANDLOOM_OTLP_TRACES_ENDPOINT.");
        }
        String host = uri.getHost();
        boolean localHttp = "http".equalsIgnoreCase(uri.getScheme()) && host != null
                && LOOPBACK.stream().anyMatch(host::equalsIgnoreCase);
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        if ((!localHttp && !https) || host == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalStateException("Для OTLP укажи HTTPS-адрес либо локальный HTTP-адрес.");
        }
        return uri;
    }

    public Operation start(String name, SpanKind kind) {
        return new Operation(name, tracer.spanBuilder(name).setSpanKind(kind).startSpan(), sink);
    }

    public void injectTrace(HttpRequest.Builder request) {
        if (provider != null) {
            W3CTraceContextPropagator.getInstance().inject(Context.current(), request, HttpRequest.Builder::setHeader);
        }
    }

    @Override
    public void close() {
        if (provider != null) {
            provider.shutdown().join(5, TimeUnit.SECONDS);
        }
    }

    public static final class Operation implements AutoCloseable {
        private final Span span;
        private final Scope scope;
        private final Consumer<String> sink;
        private final long started = System.nanoTime();
        private final Map<String, Object> fields = new LinkedHashMap<>();
        private boolean successful;

        private Operation(String name, Span span, Consumer<String> sink) {
            this.span = span;
            this.scope = span.makeCurrent();
            this.sink = sink;
            fields.put("event", name);
            fields.put("service", SERVICE);
            fields.put("trace_id", span.getSpanContext().getTraceId());
            fields.put("span_id", span.getSpanContext().getSpanId());
        }

        public void attribute(String name, String value) {
            fields.put(name, value);
            span.setAttribute(name, value);
        }

        public void attribute(String name, long value) {
            fields.put(name, value);
            span.setAttribute(name, value);
        }

        public void attribute(String name, boolean value) {
            fields.put(name, value);
            span.setAttribute(name, value);
        }

        public void success() {
            successful = true;
        }

        @Override
        public void close() {
            span.setStatus(successful ? StatusCode.OK : StatusCode.ERROR);
            scope.close();
            span.end();
            if (sink != null) {
                fields.put("timestamp", Instant.now().toString());
                fields.put("status", successful ? "ok" : "error");
                fields.put("duration_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                try {
                    sink.accept(JSON.writeValueAsString(fields));
                } catch (JsonProcessingException exception) {
                    sink.accept("{\"event\":\"telemetry.serialization_error\"}");
                }
            }
        }
    }
}
