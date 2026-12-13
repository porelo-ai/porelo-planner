package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.junit.jupiter.api.Test;

class InstallationOverCallsTest {

    private static Map<String, Object> answer(final String kind) {
        final Map<String, Object> answer = new HashMap<>();
        answer.put("kind", kind);
        return answer;
    }

    @Test
    void aLocalOrHostInstallationIsFull() {
        // Harm: a person with the full installation is told plans need it.
        for (final String kind : new String[] {"local", "host"}) {
            assertThat(InstallationOverCalls.fact(answer(kind)).kind())
                    .as(kind)
                    .isEqualTo(Installation.Kind.FULL);
        }
    }

    @Test
    void theMinimalInstallationCarriesPorelosStepAndCommand() {
        // Harm: the planner says the step in words of its own, which drift from Porelo's.
        final Map<String, Object> answer = answer("minimal");
        answer.put("step", "Install the full installation.");
        answer.put("command", "echo marker");

        final Installation.Fact fact = InstallationOverCalls.fact(answer);

        assertThat(fact.kind()).isEqualTo(Installation.Kind.MINIMAL);
        assertThat(fact.step()).isEqualTo("Install the full installation.");
        assertThat(fact.command()).isEqualTo("echo marker");
    }

    @Test
    void anAnswerThatSaysNoKnownKindIsUnreadableNeverAGuess() {
        // Harm: a broken or newer answer is taken for one kind, and plans are made or refused
        // for no reason the person can see.
        assertThat(InstallationOverCalls.fact(answer("minimal")).kind())
                .as("minimal without its step")
                .isEqualTo(Installation.Kind.UNREADABLE);
        assertThat(InstallationOverCalls.fact(answer("other")).kind())
                .as("a kind Porelo does not name")
                .isEqualTo(Installation.Kind.UNREADABLE);
        assertThat(InstallationOverCalls.fact(Map.of()).kind())
                .as("no kind")
                .isEqualTo(Installation.Kind.UNREADABLE);
    }

    @Test
    void aRefusalOrNoAnswerIsUnreadableWithItsReason() {
        // Harm: an installation Porelo cannot read is taken for the minimal one, or the reason
        // the person needs to mend it is lost.
        final FakeCalls refusing =
                new FakeCalls(
                        method -> {
                            throw new PoreloCalls.Refusal(
                                    method,
                                    "InstallationUnread",
                                    Map.of("reason", "host.yml is not root's alone"),
                                    new IllegalStateException("refused"));
                        });
        final Installation.Fact refused = new InstallationOverCalls(refusing, () -> false).read();
        assertThat(refused.kind()).isEqualTo(Installation.Kind.UNREADABLE);
        assertThat(refused.reason()).isEqualTo("host.yml is not root's alone");

        final Installation.Fact silent =
                new InstallationOverCalls(FakeCalls.silent(), () -> false).read();
        assertThat(silent.kind()).isEqualTo(Installation.Kind.UNREADABLE);
        assertThat(silent.reason()).isNotBlank();
    }

    @Test
    void oneAnswerServesAFewSecondsAndTheMockModeAsksNothing() {
        // Harm: every plan route, write and frame asks porelod, or a person's new installation is
        // never seen by a running planner.
        final FakeCalls calls = new FakeCalls(method -> answer("local"));
        final AtomicReference<Instant> now =
                new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        final Clock clock =
                new Clock() {
                    @Override
                    public java.time.ZoneId getZone() {
                        return ZoneOffset.UTC;
                    }

                    @Override
                    public Clock withZone(final java.time.ZoneId zone) {
                        return this;
                    }

                    @Override
                    public Instant instant() {
                        return now.get();
                    }
                };
        final InstallationOverCalls installation =
                new InstallationOverCalls(calls, () -> false, clock);

        installation.read();
        installation.read();
        assertThat(calls.asked).as("asked once within the time kept").hasSize(1);
        now.set(now.get().plus(InstallationOverCalls.KEPT));
        assertThat(installation.read().kind())
                .as("the last answer served at once, never waiting on Porelo")
                .isEqualTo(Installation.Kind.FULL);
        final long until = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        while (calls.asked.size() < 2 && System.nanoTime() < until) {
            Thread.onSpinWait();
        }
        assertThat(calls.asked).as("asked again beside the caller after it").hasSize(2);

        final FakeCalls none = FakeCalls.silent();
        assertThat(new InstallationOverCalls(none, () -> true).read().kind())
                .isEqualTo(Installation.Kind.FULL);
        assertThat(none.asked).as("the mock mode reaches no porelod").isEmpty();
    }
}
