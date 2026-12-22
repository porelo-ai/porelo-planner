package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.PlanHolds;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.Offered;
import org.junit.jupiter.api.Test;

/** How the holds Porelo lists are read, and that the planner starts nothing it did not read. */
class StartsHoldsOverCallsTest {

    private static Map<String, Object> hold(final String kind) {
        return Map.of("kind", kind, "id", "boot-1", "since", "2026-12-01T08:00:00Z");
    }

    private static StartsHolds.Held read(final Map<String, Object> answer) {
        return new StartsHoldsOverCalls(new FakeCalls(method -> answer)).read();
    }

    private static StartsHolds.Held holds(final List<Map<String, Object>> listed) {
        return read(Map.of("startsHeld", listed));
    }

    // Harm: no list of holds taken as none, so a restarted host starts its tasks unasked.
    @Test
    void aListThatNamesNoHoldsIsNotReadAsNone() {
        assertThat(read(Map.of("tasks", List.of())))
                .as("absent means Porelo did not read them")
                .isInstanceOf(StartsHolds.Held.NotReadable.class);
    }

    @Test
    void anEmptyListOfHoldsIsNone() {
        assertThat(read(Map.of("tasks", List.of(), "startsHeld", List.of())))
                .as("only an empty list says none")
                .isInstanceOf(StartsHolds.Held.None.class);
    }

    // Harm: a kind this planner does not know skipped, so a hold of a later Porelo is ignored.
    @Test
    void everyHoldStandsWhateverItsKind() {
        final StartsHolds.Held held =
                read(
                        Map.of(
                                "tasks",
                                List.of(),
                                "startsHeld",
                                List.of(hold("restart"), hold("maintenance"))));

        assertThat(held).isInstanceOf(StartsHolds.Held.Standing.class);
        assertThat(((StartsHolds.Held.Standing) held).holds())
                .as("each hold with its kind and when it began")
                .extracting(StartsHolds.Hold::kind, StartsHolds.Hold::since)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                "restart", Instant.parse("2026-12-01T08:00:00Z")),
                        org.assertj.core.groups.Tuple.tuple(
                                "maintenance", Instant.parse("2026-12-01T08:00:00Z")));
    }

    // Harm: a host's hold read without its reasons or its setter, so the person is shown a lift
    // that cannot work, or an emergency stop's hold is not named.
    @Test
    void anEmergencyAndAHostHoldAreReadWithWhoSetThemAndTheHostsReasons() {
        final StartsHolds.Held held =
                holds(
                        List.of(
                                Map.of(
                                        "kind",
                                        "emergency",
                                        "id",
                                        "e-1",
                                        "since",
                                        "2026-12-01T08:00:00Z",
                                        "by",
                                        "person:cli"),
                                Map.of(
                                        "kind",
                                        "host",
                                        "id",
                                        "h-1",
                                        "since",
                                        "",
                                        "by",
                                        "host:porelo-host",
                                        "reasons",
                                        List.of("lock", "down"))));

        assertThat(((StartsHolds.Held.Standing) held).holds())
                .as("each hold as Porelo listed it")
                .containsExactly(
                        new StartsHolds.Hold(
                                "emergency",
                                "e-1",
                                Instant.parse("2026-12-01T08:00:00Z"),
                                "person:cli",
                                List.of()),
                        new StartsHolds.Hold(
                                "host", "h-1", null, "host:porelo-host", List.of("lock", "down")));
    }

    // Harm: reasons in another form read as none, so a host's hold is shown as one the person
    // lifts.
    @Test
    void aHoldWhoseReasonsAreNoListOfWordsIsNotReadable() {
        final Map<String, Object> host =
                Map.of("kind", "host", "id", "h-1", "since", "", "reasons", "lock");

        assertThat(holds(List.of(host)))
                .as("it holds, and the starter asks again")
                .isInstanceOf(StartsHolds.Held.NotReadable.class);
    }

    @Test
    void aListWithAnEntryThatIsNoHoldIsNotReadable() {
        assertThat(read(Map.of("tasks", List.of(), "startsHeld", List.of("restart"))))
                .as("a form Porelo's contract does not give is no answer, so it holds")
                .isInstanceOf(StartsHolds.Held.NotReadable.class);
    }

    // Harm: an unexpected failure inside the call ends the starter's retries, so the ordered work
    // waits for an unrelated change.
    @Test
    void anyFailureOfTheCallIsNotReadableNotAnEscapedException() {
        final StartsHolds.Held held =
                new StartsHoldsOverCalls(
                                new FakeCalls(
                                        method -> {
                                            throw new IllegalStateException("echo marker");
                                        }))
                        .read();

        assertThat(held)
                .as("it holds, and the starter asks again")
                .isInstanceOf(StartsHolds.Held.NotReadable.class);
    }

    // Harm: a time made up from an unreadable one is taken for what Porelo said.
    @Test
    void aTimeThatCannotBeReadIsNoTimeNotTheEpoch() {
        final StartsHolds.Held held =
                read(
                        Map.of(
                                "tasks",
                                List.of(),
                                "startsHeld",
                                List.of(
                                        Map.of(
                                                "kind",
                                                "restart",
                                                "id",
                                                "boot-1",
                                                "since",
                                                "echo marker"))));

        assertThat(((StartsHolds.Held.Standing) held).holds())
                .as("the hold stands, its time is not known")
                .singleElement()
                .extracting(StartsHolds.Hold::since)
                .isNull();
    }

    @Test
    void aConnectionThatBreaksIsNotReadable() {
        assertThat(new StartsHoldsOverCalls(FakeCalls.silent()).read())
                .as("no answer holds the starts back")
                .isInstanceOf(StartsHolds.Held.NotReadable.class);
    }

    /** Takes each Start asked and fails every List. */
    private static final class Broken extends ScriptedPorelo {
        final List<String> asked = new ArrayList<>();

        @Override
        public Map<String, Object> call(
                final String method, final Map<String, Object> parameters, final Duration limit) {
            asked.add(method);
            throw new TaskRecords.Unanswered("The connection broke before " + method);
        }

        @Override
        public void follow(
                final String method,
                final Map<String, Object> parameters,
                final Predicate<Map<String, Object>> reply) {
            asked.add(method);
            reply.test(Map.of("container", "repo-1"));
        }
    }

    // Harm: a start made on a connection that never told whether a hold stands.
    @Test
    void aConnectionBrokenBeforeTheReadStartsNothing() {
        final Broken calls = new Broken();
        final OfferStarts rule =
                new OfferStarts(
                        new StartsOverCalls(
                                calls,
                                (project, key) -> new TaskLookup.Found.NotFound(),
                                Duration.ofMillis(5)),
                        (project, key) -> new TaskLookup.Found.NotReadable(),
                        report -> {},
                        "box",
                        new StockEnds(KeyStocks.unavailable()),
                        new StartsHoldsOverCalls(calls),
                        new OfferStarts.KeyAsk(
                                java.time.Duration.ofMinutes(3),
                                java.time.Clock.systemUTC(),
                                (project, offer, on) -> {}));
        final Role author =
                new Role(
                        "author",
                        Role.End.PUSHES_WORK,
                        Role.Workspace.OWN,
                        false,
                        true,
                        List.of(Role.Right.PUSH, Role.Right.REPLY));
        final OfferStarts.Candidate offer =
                new OfferStarts.Candidate(
                        new Offered(
                                "k1",
                                new WorkOrder.Task(
                                        "repo",
                                        List.of("repo#1"),
                                        author,
                                        "claude",
                                        "opus",
                                        null,
                                        "UNATTENDED",
                                        "go")),
                        null,
                        "r1",
                        false);

        assertThat(rule.pass("example", List.of(offer)))
                .as("the offer waits for the next read")
                .isEqualTo(OfferStarts.Next.AGAIN);

        assertThat(calls.asked).as("only the read was tried, no Start").containsExactly("List");
    }

    private static StartsHoldsOverCalls readFrom(final Map<String, Object> answer) {
        final StartsHoldsOverCalls holds =
                new StartsHoldsOverCalls(new FakeCalls(method -> answer));
        holds.read();
        return holds;
    }

    private static Map<String, Object> listed(final Object usage, final Object deputy) {
        final Map<String, Object> answer = new java.util.HashMap<>();
        answer.put("tasks", List.of());
        answer.put("startsHeld", List.of());
        answer.put("usageReached", usage);
        answer.put("deputy", deputy);
        return answer;
    }

    // Harm: an agent started against a provider that refuses it, its limit not read.
    @Test
    void theUsageLimitsAndTheDeputyAreReadFromTheSameListAsTheHolds() {
        final StartsHoldsOverCalls holds =
                readFrom(
                        listed(
                                List.of(
                                        Map.of(
                                                "agent",
                                                "claude",
                                                "provider",
                                                "anthropic",
                                                "since",
                                                "2026-12-11T05:00:00Z",
                                                "until",
                                                "2026-12-11T09:00:00Z")),
                                Map.of("state", "NONE")));

        assertThat(holds.usage())
                .isEqualTo(
                        new PlanHolds.Usage.Read(
                                List.of(
                                        new PlanHolds.Limit(
                                                "claude",
                                                "anthropic",
                                                Instant.parse("2026-12-11T09:00:00Z")))));
        assertThat(holds.deputyLive()).as("no deputy set up holds nothing").isTrue();
        assertThat(readFrom(listed(List.of(), Map.of("state", "LIVE"))).usage())
                .isEqualTo(PlanHolds.Usage.NONE);
        assertThat(readFrom(listed(List.of(), Map.of("state", "DOWN"))).deputyLive())
                .as("a deputy that is down")
                .isFalse();
    }

    // Harm: a fail-open read: an answer the planner cannot read taken as no limit or a live deputy.
    @Test
    void anAnswerInAnotherFormOrNoneHoldsEveryAgentAndTheDeputy() {
        final Map<String, Object> noAgent = Map.of("provider", "anthropic", "since", "x");
        final Map<String, Object> numberAgent = Map.of("agent", 3, "provider", "anthropic");
        final Map<String, Object> numberProvider = Map.of("agent", "claude", "provider", 3);
        final List<Object> nullEntry = new ArrayList<>();
        nullEntry.add(null);
        for (final Object usage :
                List.of(
                        "none",
                        Map.of("agent", "claude"),
                        List.of(noAgent),
                        List.of(numberAgent),
                        List.of(numberProvider),
                        nullEntry)) {
            assertThat(readFrom(listed(usage, Map.of("state", "NONE"))).usage())
                    .as("usageReached %s", usage)
                    .isInstanceOf(PlanHolds.Usage.Unreadable.class);
        }
        for (final Object deputy : List.of("LIVE", Map.of(), Map.of("state", "SLEEPING"))) {
            assertThat(readFrom(listed(List.of(), deputy)).deputyLive())
                    .as("deputy %s", deputy)
                    .isFalse();
        }
        final StartsHoldsOverCalls older =
                readFrom(Map.of("tasks", List.of(), "startsHeld", List.of()));
        assertThat(older.usage())
                .as("an older porelod")
                .isInstanceOf(PlanHolds.Usage.Unreadable.class);
        assertThat(older.deputyLive()).as("an older porelod").isFalse();
        final StartsHoldsOverCalls silent = new StartsHoldsOverCalls(FakeCalls.silent());
        silent.read();
        assertThat(silent.usage()).as("no answer").isInstanceOf(PlanHolds.Usage.Unreadable.class);
        assertThat(silent.deputyLive()).as("no answer").isFalse();
    }

    // Harm: the mock board's planning tests held by a porelod the mock never asks.
    @Test
    void theMockModeReadsNoLimitAndNoDeputy() {
        final StartsHoldsOverCalls mock = new StartsHoldsOverCalls(FakeCalls.silent(), () -> true);
        mock.read();
        assertThat(mock.usage()).isEqualTo(PlanHolds.Usage.NONE);
        assertThat(mock.deputyLive()).isTrue();
    }

    // Harm: a limit or a deputy read as clear once stays clear after porelod stops answering.
    @Test
    void aFailedListAfterAGoodOneHoldsAgain() {
        final java.util.concurrent.atomic.AtomicBoolean answers =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        final StartsHoldsOverCalls holds =
                new StartsHoldsOverCalls(
                        new FakeCalls(
                                method -> {
                                    if (!answers.get()) {
                                        throw new TaskRecords.Unanswered("echo marker");
                                    }
                                    return listed(List.of(), Map.of("state", "LIVE"));
                                }));
        holds.read();
        assertThat(holds.usage()).isEqualTo(PlanHolds.Usage.NONE);
        assertThat(holds.deputyLive()).isTrue();

        answers.set(false);
        holds.read();

        assertThat(holds.usage()).isInstanceOf(PlanHolds.Usage.Unreadable.class);
        assertThat(holds.deputyLive()).isFalse();
        assertThat(
                        readFrom(
                                        listed(
                                                List.of(
                                                        Map.of(
                                                                "agent",
                                                                "claude",
                                                                "provider",
                                                                "anthropic",
                                                                "until",
                                                                3)),
                                                Map.of("state", "NONE")))
                                .usage())
                .as("an until that is no text")
                .isInstanceOf(PlanHolds.Usage.Unreadable.class);
    }
}
