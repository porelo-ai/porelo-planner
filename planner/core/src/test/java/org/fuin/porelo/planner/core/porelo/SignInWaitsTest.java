package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.porelo.OfferStarts.Candidate;
import org.fuin.porelo.planner.core.porelo.OfferStarts.Next;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.junit.jupiter.api.Test;

/** Starts whose agent is not signed in wait together and go out again after the sign-in. */
class SignInWaitsTest {

    private static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH));

    /** One retry period. */
    private static final Duration RETRY = Duration.ofSeconds(5);

    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    private final Clock clock =
            new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(final ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now;
                }
            };

    /** The agents Porelo's Start refuses as not signed in. */
    private final Set<String> refusedAs = new HashSet<>();

    /** Whether Porelo's Start finds the Porelo-Vault locked. */
    private boolean locked;

    /** Porelo's answer about the sign-ins, or null for the agents its Start refuses. */
    private SignInLooks.@org.jspecify.annotations.Nullable Look look;

    private int looks;

    /** The keys of the Starts Porelo was sent, in order. */
    private final List<String> sent = new ArrayList<>();

    private final List<Report> refused = new ArrayList<>();

    /** The offers a Start of an earlier life of the planner went out for. */
    private final Set<String> sentBefore = new HashSet<>();

    private final OfferStarts rule =
            new OfferStarts(
                    this::start,
                    new FakeTaskLookup(),
                    refused::add,
                    "box",
                    new StockEnds(new FakeKeyStocks()),
                    new FakeStartsHolds(),
                    new OfferStarts.KeyAsk(
                            Duration.ofMinutes(3), clock, (project, offer, on) -> {}),
                    null,
                    new Takes(),
                    StartPlaces.NONE,
                    new FakeOfferedFunctions(),
                    MemoryLooks.NONE,
                    new SignInAsks(
                            () -> {
                                looks++;
                                return look == null ? signedOut(refusedAs) : look;
                            },
                            RETRY,
                            Duration.ofMinutes(5)));

    /** The answer of a Porelo that knows the agents as signed out and lists no other. */
    static SignInLooks.Look signedOut(final Set<String> agents) {
        final Map<String, SignInLooks.State> states = new HashMap<>();
        agents.forEach(agent -> states.put(agent, SignInLooks.State.SIGNED_OUT));
        return new SignInLooks.Look.Answered(states);
    }

    /** The answer of a Porelo in which claude is signed in, with whichever provider. */
    private static SignInLooks.Look claude(final SignInLooks.State state) {
        return new SignInLooks.Look.Answered(Map.of("claude", state));
    }

    /** Takes that keep the Start of each offer sent before a restart, and no other. */
    private final class Takes implements OfferTakes {
        @Override
        public Take take(final String project, final String offer) {
            return sentBefore.contains(offer)
                    ? new Take.Taken(true, false)
                    : OfferTakes.NONE.take(project, offer);
        }

        @Override
        public boolean unanswered(final String project, final String offer) {
            return sentBefore.contains(offer);
        }

        @Override
        public boolean sent(
                final String project,
                final String offer,
                final @org.jspecify.annotations.Nullable Instant releaseEnd) {
            return OfferTakes.NONE.sent(project, offer, releaseEnd);
        }

        @Override
        public boolean unsent(final String project, final String offer) {
            return OfferTakes.NONE.unsent(project, offer);
        }

        @Override
        public void owe(final String project, final String offer) {
            OfferTakes.NONE.owe(project, offer);
        }
    }

    private PoreloStarts.Outcome start(final PoreloStarts.Offer offer) {
        sent.add(offer.callerKey());
        if (locked) {
            return new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked());
        }
        // Porelo chooses its own agent where the order names none.
        final String agent = offer.agent().isBlank() ? "claude" : offer.agent();
        return refusedAs.contains(agent)
                ? new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.SignInNeeded(agent))
                : new PoreloStarts.Outcome.Started("box-" + offer.callerKey());
    }

    private static Candidate offer(final String key, final String agent) {
        return offer(key, agent, "");
    }

    private static Candidate offer(final String key, final String agent, final String model) {
        return new Candidate(
                new Offered(
                        key,
                        new WorkOrder.Task(
                                "repo",
                                List.of("repo#1"),
                                AUTHOR,
                                agent,
                                model,
                                null,
                                "UNATTENDED",
                                "go")),
                null,
                "r1",
                false);
    }

    private StartResult result(final String key) {
        return rule.result("p", key);
    }

    @Test
    void oneRefusedStartKeepsEveryStartOfItsAgentAndNoOther() {
        // Harm: each waiting start is sent to Porelo at every pass though its agent is not signed
        // in, or an agent that is signed in waits for one that is not.
        refusedAs.add("claude");
        final List<Candidate> offers =
                List.of(offer("k1", "claude"), offer("k2", "claude"), offer("k3", "codex"));

        assertThat(rule.pass("p", offers)).as("the pass comes back").isEqualTo(Next.AGAIN);
        assertThat(sent).as("one Start of the agent, and the other's").containsExactly("k1", "k3");
        assertThat(looks).as("its refusal said it already").isZero();
        rule.pass("p", offers);

        assertThat(sent).as("no Start more").containsExactly("k1", "k3");
        assertThat(looks).as("one look for both").isEqualTo(1);
        assertThat(List.of(result("k1"), result("k2")))
                .containsOnly(StartResult.Waiting.forSignIn("claude"));
        assertThat(result("k3")).isEqualTo(new StartResult.Started("box-k3", "box"));
        assertThat(refused).as("nobody is asked").isEmpty();

        refusedAs.clear();
        assertThat(rule.pass("p", offers)).as("nothing waits any more").isEqualTo(Next.DONE);
        rule.pass("p", offers);

        assertThat(sent).as("each once after the sign-in").containsExactly("k1", "k3", "k1", "k2");
        assertThat(looks).as("and nobody is asked for it again").isEqualTo(2);
    }

    @Test
    void twoAgentsWaitEachForItsOwnSignInWithOneLookAPass() {
        // Harm: the sign-in of one agent does not free its start, as another agent still waits.
        refusedAs.addAll(List.of("claude", "codex"));
        final List<Candidate> offers = List.of(offer("k1", "claude"), offer("k2", "codex"));
        rule.pass("p", offers);
        refusedAs.remove("codex");
        now = now.plus(RETRY);
        rule.pass("p", offers);

        assertThat(looks).as("one look for both agents").isEqualTo(1);
        assertThat(sent).containsExactly("k1", "k2", "k2");
        assertThat(result("k1")).isEqualTo(StartResult.Waiting.forSignIn("claude"));
        assertThat(result("k2")).isEqualTo(new StartResult.Started("box-k2", "box"));
    }

    /** Passes once a retry period for a while, and tells after how many seconds a Start went. */
    private List<Long> startsWithin(final Duration span, final List<Candidate> offers) {
        final Instant begun = now;
        final List<Long> at = new ArrayList<>();
        while (!now.isAfter(begun.plus(span))) {
            final int before = sent.size();
            rule.pass("p", offers);
            for (int each = before; each < sent.size(); each++) {
                at.add(Duration.between(begun, now).toSeconds());
            }
            now = now.plus(RETRY);
        }
        return at;
    }

    @Test
    void aStartRefusedThoughItsAgentIsSignedInIsTriedAfterPausesThatDouble() {
        // Harm: a sign-in for another provider of the agent has every start sent and refused at
        // each pass, or keeps it from ever being tried again.
        refusedAs.add("claude");
        look = claude(SignInLooks.State.SIGNED_IN);
        final List<Candidate> offers = List.of(offer("k1", "claude"), offer("k2", "claude"));

        assertThat(startsWithin(Duration.ofSeconds(80), offers))
                .as("the seconds after which one of the two went out")
                .containsExactly(0L, 5L, 15L, 35L, 75L);
        assertThat(sent).as("one speaks for both").containsOnly("k1");
        assertThat(result("k2")).isEqualTo(StartResult.Waiting.forSignIn("claude"));

        refusedAs.clear();
        assertThat(startsWithin(Duration.ofMinutes(10), offers))
                .as("both once the pause is over, 155 seconds after the first")
                .containsExactly(70L, 70L);
        assertThat(sent.subList(5, 7)).as("each under its key").containsExactly("k1", "k2");
        assertThat(result("k1")).isEqualTo(new StartResult.Started("box-k1", "box"));
    }

    @Test
    void thePauseNeverGetsLongerThanFiveMinutes() {
        // Harm: after a night a start waits for hours after the sign-in.
        refusedAs.add("claude");
        look = claude(SignInLooks.State.CANNOT_SAY);

        final List<Long> at = startsWithin(Duration.ofMinutes(30), List.of(offer("k1", "claude")));

        assertThat(at).containsExactly(0L, 5L, 15L, 35L, 75L, 155L, 315L, 615L, 915L, 1215L, 1515L);
    }

    @Test
    void anotherAnswerAboutTheAgentSendsItsStartAtOnceAndBeginsThePausesAnew() {
        // Harm: the person signs in and the start waits out a pause of minutes.
        refusedAs.add("claude");
        look = claude(SignInLooks.State.CANNOT_SAY);
        final List<Candidate> offers = List.of(offer("k1", "claude"));
        startsWithin(Duration.ofSeconds(80), offers);
        look = claude(SignInLooks.State.SIGNED_IN);

        assertThat(startsWithin(Duration.ofSeconds(20), offers)).containsExactly(0L, 5L, 15L);
    }

    @Test
    void aStartWithAnotherModelOfTheAgentIsTriedForItself() {
        // Harm: a model whose provider is signed in waits for the sign-in of another provider.
        refusedAs.add("claude");
        look = claude(SignInLooks.State.SIGNED_IN);
        rule.pass("p", List.of(offer("k1", "claude", "opus")));
        refusedAs.clear();
        rule.pass("p", List.of(offer("k1", "claude", "opus"), offer("k2", "claude", "of-another")));

        assertThat(sent).containsExactly("k1", "k2");
    }

    @Test
    void anUnansweredLookKeepsTheStartWaiting() {
        // Harm: a Porelo that restarts makes each waiting start take its issues again.
        refusedAs.add("claude");
        rule.pass("p", List.of(offer("k1", "claude")));
        look = new SignInLooks.Look.Unanswered();

        assertThat(rule.pass("p", List.of(offer("k1", "claude")))).isEqualTo(Next.AGAIN);
        assertThat(sent).containsExactly("k1");
        assertThat(result("k1")).isEqualTo(StartResult.Waiting.forSignIn("claude"));
    }

    @Test
    void aVaultLockedInBetweenIsWaitedForAndTheSignInAfterIt() {
        // Harm: a vault that locks while an agent is not signed in ends the wait for good.
        refusedAs.add("claude");
        final List<Candidate> offers = List.of(offer("k1", "claude"));
        rule.pass("p", offers);
        // With the vault locked, Porelo cannot say who is signed in.
        look = claude(SignInLooks.State.VAULT_LOCKED);
        locked = true;
        now = now.plus(RETRY);
        rule.pass("p", offers);
        assertThat(result("k1"))
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.VAULT_LOCKED));

        look = null;
        locked = false;
        rule.pass("p", offers);
        assertThat(result("k1")).isEqualTo(StartResult.Waiting.forSignIn("claude"));
        refusedAs.clear();
        // The vault's answer ended the first wait, so the refusal after it begins a new pause.
        now = now.plus(RETRY);
        rule.pass("p", offers);
        assertThat(result("k1")).isEqualTo(new StartResult.Started("box-k1", "box"));
    }

    @Test
    void aStartThatLeavesTheAgentToPoreloWaitsForTheOneItNamed() {
        // Harm: an order without an agent waits for the sign-in of no agent, so for ever.
        refusedAs.add("claude");
        final List<Candidate> offers = List.of(offer("k1", ""));
        rule.pass("p", offers);
        rule.pass("p", offers);
        assertThat(sent).containsExactly("k1");
        assertThat(result("k1")).isEqualTo(StartResult.Waiting.forSignIn("claude"));

        refusedAs.clear();
        rule.pass("p", offers);
        assertThat(sent).containsExactly("k1", "k1");
    }

    @Test
    void aStartSentBeforeARestartIsStillLookedForWhileItsAgentIsNotSignedIn() {
        // Harm: a task that runs since before the restart is not followed until the sign-in.
        refusedAs.add("claude");
        sentBefore.add("k2");
        rule.pass("p", List.of(offer("k1", "claude"), offer("k2", "claude")));

        assertThat(result("k2")).isNotInstanceOf(StartResult.Waiting.class);
        assertThat(sent).as("it is looked for, never sent").containsExactly("k1");
    }

    @Test
    void anAgentIsNamedByTheWaitForItsSignInAndByNoOther() {
        // Harm: the person is told of a missing sign-in and not whose.
        assertThatThrownBy(() -> new StartResult.Waiting(StartResult.WaitsOn.SIGN_IN_NEEDED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () ->
                                new StartResult.Waiting(
                                        StartResult.WaitsOn.VAULT_LOCKED,
                                        null,
                                        List.of(),
                                        "claude"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PlanHeld(PlanHeld.Code.SIGN_IN_NEEDED))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
