package org.fuin.porelo.planner.app.porelo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.contracts.daemon.machine.InstallationAnswer;
import org.fuin.porelo.contracts.daemon.machine.InstallationRequest;
import org.fuin.porelo.contracts.daemon.machine.InstalledFeature;
import org.fuin.porelo.contracts.daemon.machine.MachineClient;
import org.fuin.porelo.contracts.daemon.machine.Operation;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.jspecify.annotations.Nullable;

/**
 * This computer's installation, as Porelo's {@code Installation} answers it, of which only the
 * feature {@code matrix} counts: plans need the Matrix homeserver installed, on a local
 * installation and a host alike, and no other feature in its place. An answer that cannot be read,
 * or that says nothing of the homeserver, is unreadable, never taken for a missing one. Only the
 * first read waits for Porelo: after it the last answer is served at once, since plan routes,
 * writes under the work record's lock and the board's frames all ask, and one that is a few seconds
 * old is asked again beside the caller, one ask at a time. A call of a plan that an old answer
 * would refuse waits for a new one, and so does every release of a drafted plan.
 */
public final class InstallationOverCalls implements Installation {

    /**
     * How long the call may take, before the factor {@code services}: longer than the 10 s Porelo
     * waits for its installation, so its own reason arrives.
     */
    private static final Duration LIMIT = Duration.ofSeconds(15);

    /** How long one answer is taken as the installation. */
    static final Duration KEPT = Duration.ofSeconds(5);

    private final PoreloCalls calls;

    private final BooleanSupplier mock;

    private final Clock clock;

    private record Read(Fact fact, Instant at, long turn) {}

    /** Orders the asks, since two may begin at the same instant of the clock. */
    private final java.util.concurrent.atomic.AtomicLong turns =
            new java.util.concurrent.atomic.AtomicLong();

    private volatile @Nullable Read last;

    private final java.util.concurrent.atomic.AtomicBoolean asking =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Reads over porelod's socket, outside the mock mode, which reaches no porelod and plans as
     * with the homeserver.
     *
     * @param calls the calls to porelod
     * @param mock whether the planner serves the mock board
     */
    public InstallationOverCalls(final PoreloCalls calls, final BooleanSupplier mock) {
        this(calls, mock, Clock.systemUTC());
    }

    InstallationOverCalls(final PoreloCalls calls, final BooleanSupplier mock, final Clock clock) {
        this.calls = calls;
        this.mock = mock;
        this.clock = clock;
    }

    @Override
    public Fact read() {
        if (mock.getAsBoolean()) {
            return Fact.ready();
        }
        final @Nullable Read kept = last;
        if (kept == null) {
            // The first read waits for Porelo's answer: there is nothing older to serve.
            return ask();
        }
        if (old(kept)) {
            // Asked beside the caller, which may hold the work record's lock, and once at a time.
            if (asking.compareAndSet(false, true)) {
                Thread.ofVirtual()
                        .name("installation-read")
                        .start(
                                () -> {
                                    try {
                                        ask();
                                    } finally {
                                        asking.set(false);
                                    }
                                });
            }
        }
        return kept.fact();
    }

    @Override
    public Fact readForPlans() {
        final Fact fact = read();
        final @Nullable Read kept = last;
        // Only a refusal waits for Porelo: an old answer that allows plans is asked beside.
        if (fact.plansGoOn() || kept == null) {
            return fact;
        }
        // The ask beside this call may have ended meanwhile: its answer is the newer one.
        return old(kept) ? ask() : kept.fact();
    }

    @Override
    public Fact readForRelease() {
        return mock.getAsBoolean() ? Fact.ready() : ask();
    }

    private boolean old(final Read kept) {
        final Instant now = clock.instant();
        return !kept.at().plus(KEPT).isAfter(now) || kept.at().isAfter(now);
    }

    private Fact ask() {
        final long turn = turns.incrementAndGet();
        final Instant begun = clock.instant();
        final Fact fact = asked();
        synchronized (asking) {
            // A slower answer to an earlier ask never replaces that of a later one, nor is told.
            final @Nullable Read kept = last;
            if (kept != null && kept.turn() > turn) {
                return kept.fact();
            }
            last = new Read(fact, begun, turn);
        }
        return fact;
    }

    private Fact asked() {
        final InstallationAnswer answer;
        try {
            answer =
                    calls.call(
                            Operation.INSTALLATION,
                            LIMIT,
                            (porelod, limits) ->
                                    new MachineClient(porelod)
                                            .installation(new InstallationRequest(), limits));
        } catch (final PoreloCalls.Refusal refused) {
            return Fact.unreadable(
                    refused.parameters().get("reason") instanceof String reason && !reason.isBlank()
                            ? reason
                            : "Porelo refused to read the installation (" + refused.error() + ").");
        } catch (final RuntimeException unanswered) {
            // No answer, or one the wire could not read, is no installation either.
            return Fact.unreadable("Porelo did not answer what this computer's installation is.");
        }
        return fact(answer);
    }

    /**
     * What one answer says.
     *
     * @param answer the answer's members
     * @return the fact
     */
    static Fact fact(final InstallationAnswer answer) {
        for (final InstalledFeature feature : answer.features()) {
            if ("matrix".equals(feature.name())) {
                return homeserver(feature);
            }
        }
        return Fact.unreadable("Porelo's answer says nothing of the Matrix homeserver.");
    }

    private static Fact homeserver(final InstalledFeature feature) {
        final String state = feature.state();
        return switch (state) {
            case "installed" -> Fact.ready();
            case "removing" -> Fact.homeserverRemoving();
            case "absent", "installing", "partial" -> Fact.homeserverMissing();
            case "unread" ->
                    Fact.unreadable(
                            feature.reason() != null && !feature.reason().isBlank()
                                    ? feature.reason()
                                    : "Porelo cannot say whether the Matrix homeserver is"
                                            + " installed.");
            default ->
                    Fact.unreadable(
                            "Porelo answered a state of the Matrix homeserver the planner does not"
                                    + " know: "
                                    + state
                                    + ".");
        };
    }
}
