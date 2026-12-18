package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.junit.jupiter.api.Test;

class InstallationOverCallsTest {

    private static Map<String, Object> feature(final String name, final String state) {
        return Map.of(
                "name", name, "state", state, "before", false, "missing", List.of(), "holders",
                List.of());
    }

    @SafeVarargs
    private static Map<String, Object> answer(
            final String kind, final Map<String, Object>... features) {
        return Map.of("kind", kind, "features", List.of(features));
    }

    @Test
    void anInstallationWithEveryFeatureButTheHomeserverAllowsNoPlans() {
        // Harm: a plan runs on a computer whose agents cannot write to each other.
        for (final String kind : new String[] {"local", "host"}) {
            assertThat(
                            InstallationOverCalls.fact(
                                            answer(
                                                    kind,
                                                    feature("matrix", "absent"),
                                                    feature("forge", "installed"),
                                                    feature("kvm", "installed"),
                                                    feature("vm-pool", "installed"),
                                                    feature("filter", "installed")))
                                    .kind())
                    .as(kind)
                    .isEqualTo(Installation.Kind.HOMESERVER_MISSING);
        }
    }

    @Test
    void theInstalledHomeserverAllowsPlansWhateverElseTheAnswerSays() {
        // Harm: a person with the homeserver, also one there before Porelo, gets no plans.
        for (final String kind : new String[] {"local", "host"}) {
            assertThat(
                            InstallationOverCalls.fact(answer(kind, feature("matrix", "installed")))
                                    .kind())
                    .as(kind)
                    .isEqualTo(Installation.Kind.READY);
        }
        final Map<String, Object> before = new HashMap<>(feature("matrix", "installed"));
        before.put("before", true);
        assertThat(InstallationOverCalls.fact(answer("local", before)).kind())
                .as("a homeserver there before Porelo")
                .isEqualTo(Installation.Kind.READY);
    }

    @Test
    void aHomeserverNotCompletelyInstalledCountsAsMissing() {
        // Harm: a plan starts on a homeserver that takes no message yet.
        for (final String state : new String[] {"absent", "installing", "partial"}) {
            assertThat(InstallationOverCalls.fact(answer("local", feature("matrix", state))).kind())
                    .as(state)
                    .isEqualTo(Installation.Kind.HOMESERVER_MISSING);
        }
    }

    @Test
    void anAnswerThatDoesNotSayWhetherTheHomeserverIsThereIsUnreadable() {
        // Harm: a broken or newer answer is taken for a missing homeserver, and the person is
        // sent to install what is there.
        final Map<String, Object> unread = new HashMap<>(feature("matrix", "unread"));
        unread.put("reason", "the entry did not answer");
        final Installation.Fact fact = InstallationOverCalls.fact(answer("local", unread));
        assertThat(fact.kind()).as("unread").isEqualTo(Installation.Kind.UNREADABLE);
        assertThat(fact.reason()).as("Porelo's reason").contains("the entry did not answer");
        for (final Map<String, Object> each :
                List.of(
                        Map.<String, Object>of(),
                        answer("local"),
                        answer("local", feature("forge", "installed")),
                        answer("local", feature("matrix", "other")),
                        Map.<String, Object>of("kind", "local", "features", "none"))) {
            assertThat(InstallationOverCalls.fact(each).kind())
                    .as("%s", each)
                    .isEqualTo(Installation.Kind.UNREADABLE);
        }
    }

    @Test
    void aCallOfAPlanAnOldAnswerWouldRefuseAsksAgainFirst() {
        // Harm: the person installed the homeserver and the Plans page still refuses.
        final AtomicReference<String> state = new AtomicReference<>("absent");
        final FakeCalls calls =
                new FakeCalls(method -> answer("local", feature("matrix", state.get())));
        final AtomicReference<Instant> now =
                new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        final InstallationOverCalls installation =
                new InstallationOverCalls(calls, () -> false, at(now));
        assertThat(installation.readForPlans().kind())
                .isEqualTo(Installation.Kind.HOMESERVER_MISSING);

        state.set("installed");
        now.set(now.get().plus(InstallationOverCalls.KEPT));

        assertThat(installation.readForPlans().kind())
                .as("the first call after the installation")
                .isEqualTo(Installation.Kind.READY);
    }

    @Test
    void aHomeserverBeingTakenOutIsNeitherThereNorMissing() {
        // Harm: a plan is released on a homeserver that is going, or the plans that run vanish
        // while it still stands.
        assertThat(
                        InstallationOverCalls.fact(answer("local", feature("matrix", "removing")))
                                .kind())
                .as("a homeserver being taken out")
                .isEqualTo(Installation.Kind.HOMESERVER_REMOVING);
    }

    @Test
    void aReleaseNeverTrustsTheAnswerKeptFromBefore() {
        // Harm: the removal began a second ago, and the kept answer still lets a plan start.
        final AtomicReference<String> state = new AtomicReference<>("installed");
        final FakeCalls calls =
                new FakeCalls(method -> answer("local", feature("matrix", state.get())));
        final InstallationOverCalls installation = new InstallationOverCalls(calls, () -> false);
        assertThat(installation.read().kind())
                .as("the answer kept from before the removal")
                .isEqualTo(Installation.Kind.READY);

        state.set("removing");

        assertThat(installation.readForRelease().kind())
                .as("asked anew within the time an answer is kept")
                .isEqualTo(Installation.Kind.HOMESERVER_REMOVING);
    }

    @Test
    void aSlowAnswerToAnEarlierAskNeverReplacesALaterOne() throws Exception {
        // Harm: plans are refused right after the homeserver was installed, since an answer from
        // before came in last.
        final java.util.concurrent.CountDownLatch asked =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch answer =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger calls =
                new java.util.concurrent.atomic.AtomicInteger();
        final AtomicReference<Instant> now =
                new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        final InstallationOverCalls installation =
                new InstallationOverCalls(
                        new FakeCalls(
                                method -> {
                                    if (calls.incrementAndGet() > 1) {
                                        return answer("local", feature("matrix", "installed"));
                                    }
                                    asked.countDown();
                                    try {
                                        answer.await();
                                    } catch (final InterruptedException ex) {
                                        throw new IllegalStateException(ex);
                                    }
                                    return answer("local", feature("matrix", "absent"));
                                }),
                        () -> false,
                        at(now));
        final AtomicReference<Installation.Kind> slowly = new AtomicReference<>();
        final Thread slow = Thread.ofVirtual().start(() -> slowly.set(installation.read().kind()));
        asked.await();
        // The clock stands still: only the order of the asks tells the later answer.
        assertThat(installation.read().kind())
                .as("the later ask, answered first")
                .isEqualTo(Installation.Kind.READY);

        answer.countDown();
        slow.join();

        assertThat(slowly.get())
                .as("the caller of the overtaken ask gets the later answer")
                .isEqualTo(Installation.Kind.READY);
        assertThat(installation.read().kind())
                .as("the later answer stands")
                .isEqualTo(Installation.Kind.READY);
    }

    private static Clock at(final AtomicReference<Instant> now) {
        return new Clock() {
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
    }

    @Test
    void aRefusalOrNoAnswerIsUnreadableWithItsReason() {
        // Harm: an installation Porelo cannot read is taken for one without the homeserver, or the
        // reason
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
        final FakeCalls calls =
                new FakeCalls(method -> answer("local", feature("matrix", "installed")));
        final AtomicReference<Instant> now =
                new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        final InstallationOverCalls installation =
                new InstallationOverCalls(calls, () -> false, at(now));

        installation.read();
        installation.read();
        assertThat(calls.asked).as("asked once within the time kept").hasSize(1);
        now.set(now.get().plus(InstallationOverCalls.KEPT));
        assertThat(installation.read().kind())
                .as("the last answer served at once, never waiting on Porelo")
                .isEqualTo(Installation.Kind.READY);
        final long until = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
        while (calls.asked.size() < 2 && System.nanoTime() < until) {
            Thread.onSpinWait();
        }
        assertThat(calls.asked).as("asked again beside the caller after it").hasSize(2);

        final FakeCalls none = FakeCalls.silent();
        assertThat(new InstallationOverCalls(none, () -> true).read().kind())
                .isEqualTo(Installation.Kind.READY);
        assertThat(none.asked).as("the mock mode reaches no porelod").isEmpty();
    }
}
