package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Tells the window that a plan of any project on this computer changed, as Server-Sent Events, so
 * it lists the plans again; changes close together are told as one.
 */
@RestController
public class PlanEventsController {

    private static final Logger LOG = LoggerFactory.getLogger(PlanEventsController.class);

    /** How long a change waits for the changes that follow it, so they are told as one event. */
    static final Duration GATHER = Duration.ofMillis(300);

    private final PlanListService plans;
    private final PlanChanges changes;
    private final Duration keepAlive;
    private final Duration gather;

    /**
     * Makes the controller.
     *
     * @param plans the list of the projects' plans, whose refusals the stream answers first
     * @param changes the plans' changes
     * @param keepAlive how long the stream may be silent before it sends a keep-alive comment;
     *     refused when it is zero or less
     */
    @Autowired
    public PlanEventsController(
            final PlanListService plans,
            final PlanChanges changes,
            @Value("${planner.keep-alive:15s}") final Duration keepAlive) {
        this(plans, changes, keepAlive, GATHER);
    }

    PlanEventsController(
            final PlanListService plans,
            final PlanChanges changes,
            final Duration keepAlive,
            final Duration gather) {
        this.plans = plans;
        this.changes = changes;
        this.keepAlive = StoreConfiguration.positive("planner.keep-alive", keepAlive);
        this.gather = gather;
    }

    /**
     * Streams the number of the plans' last change: first at once, then after each change.
     *
     * @return the stream
     */
    @GetMapping(path = "/plans/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events() {
        // Refused here, before the stream starts, so a refusal answers problem+json as listPlans.
        plans.requirePlans();
        final SseEmitter emitter = new SseEmitter(0L);
        final Thread sender =
                Thread.ofVirtual().name("plans-events").unstarted(() -> send(emitter));
        // A stream the window or the container ended stops its sender at once.
        emitter.onCompletion(sender::interrupt);
        emitter.onTimeout(sender::interrupt);
        emitter.onError(any -> sender.interrupt());
        sender.start();
        return emitter;
    }

    private void send(final SseEmitter emitter) {
        try {
            long seen = changes.number();
            told(emitter, seen);
            Instant lastSent = Instant.now();
            while (!changes.closed()) {
                final Duration left = Duration.between(Instant.now(), lastSent.plus(keepAlive));
                final long now = changes.await(seen, left.isNegative() ? Duration.ZERO : left);
                if (changes.closed()) {
                    break;
                }
                if (now != seen) {
                    // The changes that follow close behind are told by the same event.
                    Thread.sleep(gather.toMillis());
                    seen = changes.number();
                    told(emitter, seen);
                    lastSent = Instant.now();
                } else if (!Instant.now().isBefore(lastSent.plus(keepAlive))) {
                    emitter.send(SseEmitter.event().comment(" keep-alive"));
                    lastSent = Instant.now();
                }
            }
        } catch (final IOException | RuntimeException e) {
            // The window went away.
            LOG.debug("A plans stream ended: {}", LogText.of(e.getMessage()));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                emitter.complete();
            } catch (final IllegalStateException e) {
                // Already ended by the container after an error.
                LOG.debug("A plans stream was already ended: {}", LogText.of(e.getMessage()));
            }
        }
    }

    /** Sends event {@code plans} with the number of the last change, which only grows. */
    private static void told(final SseEmitter emitter, final long number) throws IOException {
        emitter.send(
                SseEmitter.event()
                        .name("plans")
                        .id(Long.toString(number))
                        .data(Map.of("number", number), MediaType.APPLICATION_JSON));
    }
}
