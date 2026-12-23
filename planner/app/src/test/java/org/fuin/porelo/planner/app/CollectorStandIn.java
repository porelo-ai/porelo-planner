package org.fuin.porelo.planner.app;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.trace.v1.Span;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A collector on this computer that keeps what it is sent, as it was sent. */
final class CollectorStandIn implements AutoCloseable {

    private final HttpServer server;

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    private final List<ExportTraceServiceRequest> traces = new CopyOnWriteArrayList<>();

    private final List<ExportMetricsServiceRequest> metrics = new CopyOnWriteArrayList<>();

    private final List<ExportLogsServiceRequest> logs = new CopyOnWriteArrayList<>();

    private final List<byte[]> bodies = new CopyOnWriteArrayList<>();

    private CollectorStandIn(final int port) throws IOException {
        server =
                HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext(
                "/",
                call -> {
                    final byte[] body = call.getRequestBody().readAllBytes();
                    bodies.add(body);
                    switch (call.getRequestURI().getPath()) {
                        case "/v1/traces" -> traces.add(ExportTraceServiceRequest.parseFrom(body));
                        case "/v1/metrics" ->
                                metrics.add(ExportMetricsServiceRequest.parseFrom(body));
                        case "/v1/logs" -> logs.add(ExportLogsServiceRequest.parseFrom(body));
                        default -> throw new IOException("no signal's path");
                    }
                    call.sendResponseHeaders(200, -1);
                    call.close();
                });
        server.setExecutor(threads);
        server.start();
    }

    static CollectorStandIn serve() throws IOException {
        return new CollectorStandIn(0);
    }

    static CollectorStandIn at(final int port) throws IOException {
        return new CollectorStandIn(port);
    }

    URI address() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    List<Span> spans() {
        return traces.stream()
                .flatMap(sent -> sent.getResourceSpansList().stream())
                .flatMap(sent -> sent.getScopeSpansList().stream())
                .flatMap(sent -> sent.getSpansList().stream())
                .toList();
    }

    List<Span> spans(final String name) {
        return spans().stream().filter(span -> span.getName().equals(name)).toList();
    }

    List<Metric> measures() {
        return metrics.stream()
                .flatMap(sent -> sent.getResourceMetricsList().stream())
                .flatMap(sent -> sent.getScopeMetricsList().stream())
                .flatMap(sent -> sent.getMetricsList().stream())
                .toList();
    }

    List<LogRecord> lines() {
        return logs.stream()
                .flatMap(sent -> sent.getResourceLogsList().stream())
                .flatMap(sent -> sent.getScopeLogsList().stream())
                .flatMap(sent -> sent.getLogRecordsList().stream())
                .toList();
    }

    /** Every key sent: of a resource, a span, its events and links, a measure's points, a line. */
    List<String> keys() {
        final List<io.opentelemetry.proto.common.v1.KeyValue> all = new java.util.ArrayList<>();
        traces.forEach(
                sent ->
                        sent.getResourceSpansList()
                                .forEach(of -> all.addAll(of.getResource().getAttributesList())));
        metrics.forEach(
                sent ->
                        sent.getResourceMetricsList()
                                .forEach(of -> all.addAll(of.getResource().getAttributesList())));
        logs.forEach(
                sent ->
                        sent.getResourceLogsList()
                                .forEach(of -> all.addAll(of.getResource().getAttributesList())));
        for (final Span span : spans()) {
            all.addAll(span.getAttributesList());
            span.getEventsList().forEach(event -> all.addAll(event.getAttributesList()));
            span.getLinksList().forEach(link -> all.addAll(link.getAttributesList()));
        }
        for (final Metric measure : measures()) {
            measure.getHistogram()
                    .getDataPointsList()
                    .forEach(p -> all.addAll(p.getAttributesList()));
            measure.getSum().getDataPointsList().forEach(p -> all.addAll(p.getAttributesList()));
            measure.getGauge().getDataPointsList().forEach(p -> all.addAll(p.getAttributesList()));
        }
        lines().forEach(line -> all.addAll(line.getAttributesList()));
        return all.stream().map(io.opentelemetry.proto.common.v1.KeyValue::getKey).toList();
    }

    /** Whether any byte sent holds a text. */
    boolean holds(final String text) {
        return bodies.stream()
                .anyMatch(body -> new String(body, StandardCharsets.ISO_8859_1).contains(text));
    }

    boolean asked() {
        return !bodies.isEmpty();
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
