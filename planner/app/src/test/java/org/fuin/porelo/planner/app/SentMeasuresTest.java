package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.registry.otlp.CompressionMode;
import io.micrometer.registry.otlp.OtlpMetricsSender;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/** What an answer of whatever listens at the collector's address can make the measures do. */
class SentMeasuresTest {

    private static final Duration WITHIN = Duration.ofMillis(500);

    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    @BeforeEach
    void listen() {
        lines.start();
        ((Logger) LoggerFactory.getLogger(TelemetrySwitch.class)).addAppender(lines);
    }

    @AfterEach
    void stop() {
        ((Logger) LoggerFactory.getLogger(TelemetrySwitch.class)).detachAppender(lines);
        threads.shutdownNow();
    }

    private HttpServer server() throws IOException {
        final HttpServer server =
                HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        return server;
    }

    private static void send(final HttpServer to) throws Exception {
        final URI address = URI.create("http://127.0.0.1:" + to.getAddress().getPort());
        final SentMeasures measures =
                new SentMeasures(
                        new TelemetrySwitch(
                                TelemetrySwitch.Rule.ON,
                                address,
                                Duration.ofSeconds(60),
                                Duration.ofSeconds(1)),
                        WITHIN);
        measures.send(
                OtlpMetricsSender.Request.builder(new byte[0])
                        .address(address + "/v1/metrics")
                        .headers(Map.of())
                        .compressionMode(CompressionMode.NONE)
                        .build());
        measures.last().join();
    }

    private List<String> said() {
        return lines.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void aRedirectIsNotFollowedAndCountsAsNotDelivered(final int status) throws Exception {
        // Harm: whatever holds the port has the measures sent to an address nobody named.
        final HttpServer first = server();
        try (CollectorStandIn second = CollectorStandIn.serve()) {
            first.createContext(
                    "/",
                    call -> {
                        call.getRequestBody().readAllBytes();
                        call.getResponseHeaders().set("Location", second.address() + "/v1/metrics");
                        call.sendResponseHeaders(status, -1);
                        call.close();
                    });
            first.start();
            send(first);
            assertThat(second.asked()).as("the other address was asked").isFalse();
            assertThat(said()).as("the loss is said").hasSize(1);
        } finally {
            first.stop(0);
        }
    }

    @Test
    void anAnswerThatTricklesIsLeftOnceTheWholeSendingTookItsTime() throws Exception {
        // Harm: the thread that publishes hangs until the planner stops, and no measure leaves.
        final HttpServer slow = server();
        slow.createContext(
                "/",
                call -> {
                    call.getRequestBody().readAllBytes();
                    call.sendResponseHeaders(200, 0);
                    try (OutputStream out = call.getResponseBody()) {
                        for (int i = 0; i < 80; i++) {
                            out.write('x');
                            out.flush();
                            Thread.sleep(100);
                        }
                    } catch (final InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    }
                });
        slow.start();
        try {
            final long began = System.nanoTime();
            send(slow);
            assertThat(Duration.ofNanos(System.nanoTime() - began))
                    .as("the wait for the answer")
                    .isLessThan(Duration.ofSeconds(5));
            assertThat(said()).as("the loss is said").hasSize(1);
        } finally {
            slow.stop(0);
        }
    }
}
