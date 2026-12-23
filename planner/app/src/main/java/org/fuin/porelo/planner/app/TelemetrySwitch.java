package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether the planner sends what it traces, and where. With nothing said it sends once a collector
 * answers on this computer and is silent until then; told to, it sends from the start and says once
 * that nothing takes it; told not to, it sends nothing and asks nobody.
 */
final class TelemetrySwitch implements AutoCloseable {

    /** The variable that switches the telemetry off, or on with any other value. */
    static final String DISABLED = "OTEL_SDK_DISABLED";

    /** The variable that names the collector. */
    static final String ENDPOINT = "OTEL_EXPORTER_OTLP_ENDPOINT";

    /** Where a collector listens when no variable names one. */
    static final URI LOCAL = URI.create("http://127.0.0.1:4318");

    /** How often a collector is looked for, before the factor {@code polling}. */
    static final Duration AGAIN = Duration.ofSeconds(60);

    /** How long a look may take, before the factor {@code services}. */
    private static final Duration LOOK = Duration.ofSeconds(1);

    private static final Logger LOG = LoggerFactory.getLogger(TelemetrySwitch.class);

    /** When the planner sends. */
    enum Rule {
        /** Never. */
        OFF,
        /** Once a collector answers. */
        ANSWERED,
        /** From the start. */
        ON
    }

    private final Rule rule;

    private final URI endpoint;

    private final Duration again;

    private final Duration look;

    private final AtomicBoolean said = new AtomicBoolean();

    private volatile boolean on;

    private volatile boolean closed;

    private @Nullable Thread looking;

    /** Completed as the planner begins to stop. */
    private final CompletableFuture<@Nullable Void> stopping = new CompletableFuture<>();

    /**
     * Makes the switch.
     *
     * @param rule when the planner sends
     * @param endpoint the collector's address, without a path of its signals
     * @param again how long after a look that found none the next is made
     * @param look how long a look may take
     */
    TelemetrySwitch(
            final Rule rule, final URI endpoint, final Duration again, final Duration look) {
        this.rule = rule;
        this.endpoint = endpoint;
        this.again = again;
        this.look = look;
        this.on = rule == Rule.ON;
    }

    /**
     * Makes the switch an environment asks for.
     *
     * @param environment the planner's environment
     * @param limits the factors of the time limits
     * @return the switch; off for an address that is none, which is said without repeating it
     */
    static TelemetrySwitch of(final Map<String, String> environment, final LimitFactors limits) {
        final String disabled = environment.getOrDefault(DISABLED, "").strip();
        final String named = environment.getOrDefault(ENDPOINT, "").strip();
        Rule rule =
                "true".equalsIgnoreCase(disabled)
                        ? Rule.OFF
                        : disabled.isEmpty() && named.isEmpty() ? Rule.ANSWERED : Rule.ON;
        @Nullable URI endpoint = collector(environment);
        if (endpoint == null) {
            if (rule != Rule.OFF) {
                LOG.warn("{} names no address that can be used: no telemetry is sent", ENDPOINT);
                rule = Rule.OFF;
            }
            endpoint = LOCAL;
        }
        return new TelemetrySwitch(rule, endpoint, limits.polling(AGAIN), limits.services(LOOK));
    }

    /**
     * Where settings lead to, without asking whether a collector answers there.
     *
     * @param settings the settings, by the names of their variables
     * @return the collector's address, or null when they switch the telemetry off or name an
     *     address that is refused, which is not said, since it may hold a key
     */
    static @Nullable URI collector(final Map<String, String> settings) {
        if ("true".equalsIgnoreCase(settings.getOrDefault(DISABLED, "").strip())) {
            return null;
        }
        final String named = settings.getOrDefault(ENDPOINT, "").strip();
        return named.isEmpty() ? LOCAL : address(named);
    }

    /** Refuses what Porelo's telemetry library refuses, so an adapter sends where this does. */
    private static @Nullable URI address(final String named) {
        try {
            final URI read = new URI(named.endsWith("/") ? named.replaceFirst("/+$", "") : named);
            final boolean http =
                    "http".equals(read.getScheme()) || "https".equals(read.getScheme());
            return http
                            && read.getHost() != null
                            && read.getPort() != 0
                            && read.getPort() <= 65535
                            && read.getRawUserInfo() == null
                            && read.getRawQuery() == null
                            && read.getRawFragment() == null
                    ? read
                    : null;
        } catch (final URISyntaxException none) {
            return null;
        }
    }

    /**
     * Where a signal is sent.
     *
     * @param signal {@code traces}, {@code metrics} or {@code logs}
     * @return its address
     */
    String address(final Signal signal) {
        return endpoint + "/v1/" + signal.path;
    }

    /** What is sent. */
    enum Signal {
        TRACES("traces"),
        METRICS("metrics"),
        LOGS("logs");

        private final String path;

        Signal(final String path) {
            this.path = path;
        }
    }

    /**
     * Whether what is traced is sent now.
     *
     * @return false while no collector was found, and once the planner stopped
     */
    boolean on() {
        return on;
    }

    /** Looks for the collector on a thread of its own, so no start waits for it. */
    synchronized void start() {
        if (rule != Rule.OFF && looking == null && !closed) {
            looking = Thread.ofVirtual().name("telemetry-look").start(this::looks);
        }
    }

    private void looks() {
        try {
            while (!closed) {
                final boolean answers = answers();
                if (rule == Rule.ON) {
                    if (!answers) {
                        lost();
                    }
                    return;
                }
                if (answers) {
                    synchronized (this) {
                        on = !closed;
                    }
                    return;
                }
                Thread.sleep(again);
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    /** One connection that carries nothing. */
    private boolean answers() {
        final int port =
                endpoint.getPort() >= 0
                        ? endpoint.getPort()
                        : "https".equalsIgnoreCase(endpoint.getScheme()) ? 443 : 80;
        try (Socket socket = new Socket()) {
            socket.connect(
                    new InetSocketAddress(endpoint.getHost(), port),
                    Math.toIntExact(Math.max(1, look.toMillis())));
            return true;
        } catch (final IOException | RuntimeException none) {
            return false;
        }
    }

    /**
     * Notes that something sent did not arrive: said once, and only where sending was asked for.
     */
    void lost() {
        if (rule == Rule.ON && !closed && said.compareAndSet(false, true)) {
            LOG.warn("The telemetry's collector does not take what is sent; the planner goes on");
        }
    }

    /**
     * Answers what is completed as the planner begins to stop, from when on nobody waits for an
     * answer of the collector.
     *
     * @return the beginning of the stop
     */
    CompletableFuture<@Nullable Void> stopping() {
        return stopping;
    }

    /** Sends nothing from now on. */
    @Override
    public synchronized void close() {
        closed = true;
        on = false;
        stopping.complete(null);
        final @Nullable Thread running = looking;
        if (running != null) {
            running.interrupt();
        }
    }
}
