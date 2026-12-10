package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.store.Role;
import org.junit.jupiter.api.Test;

/** How the holds Porelo lists are read, and that the planner starts nothing it did not read. */
class StartsHoldsOverCallsTest {

    private static Map<String, Object> hold(final String kind) {
        return Map.of("kind", kind, "id", "boot-1", "since", "2026-12-01T08:00:00Z");
    }

    private static StartsHolds.Held read(final Map<String, Object> answer) {
        return new StartsHoldsOverCalls(new FakeCalls(method -> answer)).read();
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
                StartsHoldsOverCalls.held(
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

        assertThat(StartsHoldsOverCalls.held(List.of(host)))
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
    private static final class Broken implements PoreloCalls {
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
                        new StartsOverCalls(calls),
                        (project, key) -> new TaskLookup.Found.NotReadable(),
                        report -> {},
                        "box",
                        new StockEnds(KeyStocks.unavailable()),
                        new StartsHoldsOverCalls(calls),
                        new OfferStarts.KeyAsk(
                                java.time.Duration.ofMinutes(3),
                                java.time.Clock.systemUTC(),
                                (project, offer) -> {}));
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
}
