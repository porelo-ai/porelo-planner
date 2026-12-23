package org.fuin.porelo.planner.app;

import io.micrometer.registry.otlp.OtlpMetricsSender;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.v1.Metric;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Sends the measures while the switch is on, and says nothing of ones that did not arrive but to
 * the switch.
 *
 * <p>Each is sent on a thread of its own: Spring's own support closes the registry on the thread
 * that stops the planner, and the registry then sends once more and waits for the answer.
 */
final class SentMeasures implements OtlpMetricsSender {

    private final Duration within;

    private final TelemetrySwitch sending;

    private volatile CompletableFuture<@Nullable Void> last =
            CompletableFuture.completedFuture(null);

    /**
     * Makes the sender.
     *
     * @param sending whether they are sent
     * @param within how long one sending may take
     */
    SentMeasures(final TelemetrySwitch sending, final Duration within) {
        this.within = within;
        this.sending = sending;
    }

    @Override
    public void send(final Request request) {
        if (!sending.on()) {
            return;
        }
        final CompletableFuture<@Nullable Void> sent = new CompletableFuture<>();
        last = sent;
        Thread.ofVirtual()
                .name("telemetry-measures")
                .start(
                        () -> {
                            try {
                                posted(request);
                            } catch (final Exception lost) {
                                sending.lost();
                            } finally {
                                sent.complete(null);
                            }
                        });
        CompletableFuture.anyOf(sent, sending.stopping()).join();
    }

    /**
     * Answers when the last measures sent have arrived or are lost.
     *
     * @return the end of the last sending
     */
    CompletableFuture<@Nullable Void> last() {
        return last;
    }

    /**
     * Sends one body; an answer other than a success, a redirect among them, is a loss, and what it
     * says is read by nobody.
     */
    private void posted(final Request request) throws Exception {
        final HttpRequest.Builder post =
                HttpRequest.newBuilder(
                                URI.create(Objects.requireNonNull(request.getAddress(), "address")))
                        .POST(
                                HttpRequest.BodyPublishers.ofByteArray(
                                        inSeconds(request.getMetricsData())));
        request.getHeaders().forEach(post::setHeader);
        post.setHeader("Content-Type", "application/x-protobuf");
        final HttpClient client =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
        try {
            // One limit for the whole call: the request's own ends with the answer's headers.
            final int status =
                    client.sendAsync(post.build(), HttpResponse.BodyHandlers.discarding())
                            .get(within.toNanos(), TimeUnit.NANOSECONDS)
                            .statusCode();
            if (status / 100 != 2) {
                throw new IOException("not taken");
            }
        } finally {
            client.shutdownNow();
        }
    }

    /** Names the unit as OpenTelemetry does; the library sends the word {@code seconds}. */
    private static byte[] inSeconds(final byte[] made) throws IOException {
        final ExportMetricsServiceRequest.Builder measures =
                ExportMetricsServiceRequest.parseFrom(made).toBuilder();
        measures.getResourceMetricsBuilderList().stream()
                .flatMap(of -> of.getScopeMetricsBuilderList().stream())
                .flatMap(of -> of.getMetricsBuilderList().stream())
                .filter(measure -> measure.getUnit().equals("seconds"))
                .forEach((final Metric.Builder measure) -> measure.setUnit("s"));
        return measures.build().toByteArray();
    }
}
