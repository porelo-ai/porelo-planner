package org.fuin.porelo.planner.app.porelo;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.jspecify.annotations.Nullable;

/**
 * This computer's installation, as Porelo's {@code Installation} answers it: minimal, local or
 * host. Plans need a full one, local or host; under the minimal one Porelo names the step to the
 * full installation and its console command, which the planner shows as given. An answer that
 * cannot be read, a kind Porelo does not name, or a minimal one without its step is unreadable,
 * never taken for either kind. Only the first read waits for Porelo: after it the last answer is
 * served at once, since plan routes, writes under the work record's lock and the board's frames all
 * ask, and one that is a few seconds old is asked again beside the caller, one ask at a time.
 */
public final class InstallationOverCalls implements Installation {

    /** How long the call may take, before the factor {@code services}. */
    private static final Duration LIMIT = Duration.ofSeconds(10);

    /** How long one answer is taken as the installation. */
    static final Duration KEPT = Duration.ofSeconds(5);

    private final PoreloCalls calls;

    private final BooleanSupplier mock;

    private final Clock clock;

    private record Read(Fact fact, Instant at) {}

    private volatile @Nullable Read last;

    private final java.util.concurrent.atomic.AtomicBoolean asking =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Reads over porelod's socket, outside the mock mode, which reaches no porelod and plans as a
     * full installation does.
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
            return Fact.full();
        }
        final @Nullable Read kept = last;
        if (kept == null) {
            // The first read waits for Porelo's answer: there is nothing older to serve.
            return ask();
        }
        final Instant now = clock.instant();
        if (!kept.at().plus(KEPT).isAfter(now) || kept.at().isAfter(now)) {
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

    private Fact ask() {
        final Fact fact = asked();
        last = new Read(fact, clock.instant());
        return fact;
    }

    private Fact asked() {
        final Map<String, Object> answer;
        try {
            answer = calls.call("Installation", Map.of(), LIMIT);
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
    static Fact fact(final Map<String, Object> answer) {
        final Object kind = answer.get("kind");
        if ("local".equals(kind) || "host".equals(kind)) {
            return Fact.full();
        }
        if ("minimal".equals(kind)) {
            if (answer.get("step") instanceof String step
                    && !step.isBlank()
                    && answer.get("command") instanceof String command
                    && !command.isBlank()) {
                return Fact.minimal(step, command);
            }
            return Fact.unreadable(
                    "Porelo answered the minimal installation without the step to the full one.");
        }
        return Fact.unreadable("Porelo answered an installation it does not name: " + kind + ".");
    }
}
