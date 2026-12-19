package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.SaveOrder.Answer;
import org.fuin.porelo.planner.store.SaveOrder.Names;
import org.junit.jupiter.api.Test;

/**
 * Harm: two saves of one issue run side by side and one writes over the other, a later save passes
 * an earlier one of its issue, or a save waits for ever.
 */
class SaveOrderTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private static final Instant LATER = NOW.plusSeconds(60);

    private final SaveOrder order = new SaveOrder(100);

    private static Names writes(final String... names) {
        return new Names(Set.of(names), Set.of());
    }

    private void admitted(final String save, final Names names) {
        assertThat(order.admit(save, names, null))
                .as("admitting " + save)
                .isEqualTo(Answer.WAITING);
    }

    private void runs(final String save, final Names names) {
        assertThat(order.start(save, names, NOW)).as("starting " + save).isEqualTo(Answer.RUNNING);
    }

    /** Those of the saves given that could start at the time. */
    private List<String> ready(final Instant now, final String... saves) {
        return Stream.of(saves).filter(save -> order.ready(save, now)).toList();
    }

    private void waits(final String save, final Names names) {
        assertThat(order.start(save, names, NOW)).as("starting " + save).isEqualTo(Answer.WAITING);
    }

    @Test
    void aSaveThatTakesOverAPlaceStandsWhereItStood() {
        // Harm: a save judged since it arrived loses its place to one of its item that came later.
        order.admitKept("arrived", writes("AA1"));
        order.admitKept("later", writes("AA1"));
        order.replaces("arrived", "save", writes("AA1", "AA2"));
        order.admitKept("last", writes("AA2"));

        assertThat(order.holds("arrived")).as("the place was taken over").isFalse();
        assertThat(ready(NOW, "save", "later", "last")).containsExactly("save");
        order.finished("save");
        assertThat(ready(NOW, "later", "last")).containsExactly("later", "last");
    }

    // ------------------------------------------------------------------ random sequences

    /** One save as the test keeps it, beside the table and by its own count. */
    private static final class Kept {
        final int arrival;
        final Names first;
        Names names;
        Instant notBefore = Instant.MIN;
        boolean running;
        boolean renamed;
        int growths;
        int started = -1;

        Kept(final int arrival, final Names names) {
            this.arrival = arrival;
            this.first = names;
            this.names = names;
        }
    }

    private static boolean conflict(final Names one, final Names other) {
        return Stream.of("a", "b", "c", "d", "e", "f")
                .anyMatch(
                        name ->
                                one.written().contains(name)
                                                && (other.written().contains(name)
                                                        || other.read().contains(name))
                                        || other.written().contains(name)
                                                && one.read().contains(name));
    }

    private static Names drawn(final Random random) {
        final Set<String> written = new HashSet<>();
        final Set<String> read = new HashSet<>();
        for (final String name : List.of("a", "b", "c", "d", "e", "f")) {
            switch (random.nextInt(8)) {
                case 0, 1 -> written.add(name);
                case 2 -> read.add(name);
                default -> {}
            }
        }
        return new Names(written, read);
    }

    /** The names with one more written or read, or as they are when it was named already. */
    private static Names larger(final Random random, final Names names) {
        final String more = List.of("a", "b", "c", "d", "e", "f").get(random.nextInt(6));
        final Set<String> written = new HashSet<>(names.written());
        final Set<String> read = new HashSet<>(names.read());
        if (random.nextBoolean()) {
            written.add(more);
        } else if (!written.contains(more)) {
            read.add(more);
        }
        return new Names(written, read);
    }

    /** What the sequences met, so an empty draw does not pass as green as a full one. */
    private final Map<String, Integer> met = new HashMap<>();

    @Test
    void randomSequencesKeepSavesOfOneNameApartInTheOrderTheyCameAndAllEnd() {
        final long seed = new Random().nextLong();
        final Random random = new Random(seed);
        for (int round = 0; round < 400; round++) {
            // Every second sequence has few saves that grow often, so that some pass the bound.
            sequence(random, round % 2 == 0, "seed " + seed + ", round " + round);
        }
        assertThat(met)
                .as("what the sequences met, seed %d", seed)
                .containsKeys(
                        "ran",
                        "held back",
                        "grew waiting",
                        "grew running",
                        "limited",
                        "too often",
                        "read together");
    }

    private void sequence(final Random random, final boolean growing, final String where) {
        final SaveOrder table = new SaveOrder(1000);
        final Map<String, Kept> open = new LinkedHashMap<>();
        final List<Kept> ended = new ArrayList<>();
        Instant now = NOW;
        int arrivals = 0;
        int starts = 0;
        int steps = 0;
        while (steps < 60 || !open.isEmpty()) {
            final boolean drawing = steps++ < 60;
            assertThat(steps)
                    .as("the sequence ends, %s, open %s", where, open.keySet())
                    .isLessThan(2000);
            now = now.plusSeconds(1);
            if (drawing && (!growing || open.size() < 4) && random.nextInt(3) == 0) {
                final Kept kept = new Kept(arrivals, drawn(random));
                assertThat(table.admit("s" + arrivals, kept.first, null))
                        .as("admitting, %s", where)
                        .isEqualTo(Answer.WAITING);
                open.put("s" + arrivals++, kept);
                continue;
            }
            if (open.isEmpty()) {
                continue;
            }
            final List<String> ids = List.copyOf(open.keySet());
            final String id = ids.get(random.nextInt(ids.size()));
            final Kept kept = open.get(id);
            if (!kept.running) {
                final boolean grows = drawing && random.nextInt(growing ? 2 : 6) == 0;
                final Names names = grows ? larger(random, kept.names) : kept.names;
                final boolean larger = !names.equals(kept.names);
                kept.renamed |= larger;
                kept.names = names;
                final boolean free =
                        !now.isBefore(kept.notBefore)
                                && open.values().stream()
                                        .filter(o -> o != kept)
                                        .filter(o -> o.running || o.arrival < kept.arrival)
                                        .noneMatch(o -> conflict(o.names, names));
                assertThat(table.ready(id, now) || larger)
                        .as("%s is told ready, %s", id, where)
                        .isEqualTo(free || larger);
                final Answer answer = table.start(id, names, now);
                if (free) {
                    assertThat(answer).as("%s starts, %s", id, where).isEqualTo(Answer.RUNNING);
                    kept.running = true;
                    kept.started = starts++;
                    met.merge("ran", 1, Integer::sum);
                    if (open.values().stream()
                            .anyMatch(
                                    o ->
                                            o != kept
                                                    && o.running
                                                    && !Collections.disjoint(
                                                            o.names.read(), names.read()))) {
                        met.merge("read together", 1, Integer::sum);
                    }
                } else if (larger && ++kept.growths > SaveOrder.MOST_GROWTHS) {
                    assertThat(answer)
                            .as("%s grew too often, %s", id, where)
                            .isEqualTo(Answer.BUSY);
                    open.remove(id);
                    met.merge("too often", 1, Integer::sum);
                } else {
                    assertThat(answer).as("%s waits, %s", id, where).isEqualTo(Answer.WAITING);
                    met.merge(larger ? "grew waiting" : "held back", 1, Integer::sum);
                }
            } else if (drawing && random.nextInt(4) == 0) {
                kept.names = larger(random, kept.names);
                kept.renamed = true;
                kept.running = false;
                final boolean tooOften = ++kept.growths > SaveOrder.MOST_GROWTHS;
                assertThat(table.grown(id, kept.names))
                        .as("%s stops for its larger names, %s", id, where)
                        .isEqualTo(tooOften ? Answer.BUSY : Answer.WAITING);
                if (tooOften) {
                    open.remove(id);
                }
                met.merge("grew running", 1, Integer::sum);
            } else if (drawing && random.nextInt(4) == 0) {
                kept.notBefore = now.plusSeconds(random.nextInt(10));
                kept.running = false;
                assertThat(table.limited(id, kept.notBefore, null))
                        .as("%s waits for the rate, %s", id, where)
                        .isEqualTo(Answer.WAITING);
                met.merge("limited", 1, Integer::sum);
            } else {
                assertThat(table.finished(id)).as("%s ends, %s", id, where).isTrue();
                open.remove(id);
                ended.add(kept);
            }
            final List<Kept> running = open.values().stream().filter(o -> o.running).toList();
            for (final Kept one : running) {
                for (final Kept other : running) {
                    assertThat(one != other && conflict(one.names, other.names))
                            .as("s%d beside s%d, %s", one.arrival, other.arrival, where)
                            .isFalse();
                }
            }
        }
        // Read from the ends alone, apart from the rule each start was judged by.
        for (final Kept one : ended) {
            for (final Kept other : ended) {
                if (!one.renamed
                        && !other.renamed
                        && one.arrival < other.arrival
                        && conflict(one.first, other.first)) {
                    assertThat(one.started)
                            .as("s%d before s%d, %s", one.arrival, other.arrival, where)
                            .isLessThan(other.started);
                }
            }
        }
        assertThat(table.close()).as("nothing waits at the end, %s", where).isEmpty();
    }

    // ------------------------------------------------------------------ what saves share

    private static final Board BOARD =
            new Board(
                    new Revision("r1"),
                    new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                    List.of(
                            new Story(
                                    "ST1",
                                    "Title",
                                    "Idea",
                                    "High",
                                    null,
                                    List.of("AA1", "AA2"),
                                    "",
                                    null)),
                    List.of(issue("AA1"), issue("AA2")));

    private static Issue issue(final String id) {
        return new Issue(id, "planner", "Title", "Idea", null, List.of(), null, null, "Text");
    }

    private static Names named(final Set<String> read, final Command... commands) {
        return new Names(Touched.by(List.of(commands), BOARD), read);
    }

    private static Command text(final String issue) {
        return new Command.SetText(
                "text-" + issue,
                issue,
                new TextEdit(TextEdit.Kind.ISSUE, "New", Map.of(), Set.of()),
                Basis.none(),
                Recheck.none());
    }

    private static Command write(final String item, final Writes writes) {
        return new Command.Write("write-" + item, item, writes, Basis.none(), Recheck.none());
    }

    private static Command raise() {
        return write("ST1", new Writes(Map.of(), Map.of(), Map.of(), Map.of("ST1", "Highest")));
    }

    @Test
    void textEditsOfTwoIssuesOfOneStoryRunTogetherAndTwoThatRaiseTheStoryDoNot() {
        final Names one = named(Set.of(), text("AA1"));
        final Names two = named(Set.of(), text("AA2"));
        admitted("one", one);
        admitted("two", two);
        runs("one", one);
        runs("two", two);
        order.finished("one");
        order.finished("two");

        final Names raisingOne = named(Set.of(), text("AA1"), raise());
        final Names raisingTwo = named(Set.of(), text("AA2"), raise());
        admitted("one", raisingOne);
        admitted("two", raisingTwo);
        runs("one", raisingOne);
        waits("two", raisingTwo);
        order.finished("one");
        runs("two", raisingTwo);
    }

    @Test
    void aStorysDoneAndAMoveOfOneOfItsIssuesKeepTheOrderTheyCameIn() {
        // Harm: the story is set to done on a state of its issue that a save beside it changes.
        final Names done =
                named(
                        Set.of("AA1", "AA2"),
                        write("ST1", new Writes(Map.of(), Map.of("ST1", "Finished"))));
        final Names move =
                named(Set.of(), write("AA1", new Writes(Map.of("AA1", "Idea"), Map.of())));
        for (final boolean doneFirst : List.of(true, false)) {
            admitted("first", doneFirst ? done : move);
            admitted("second", doneFirst ? move : done);
            waits("second", doneFirst ? move : done);
            runs("first", doneFirst ? done : move);
            waits("second", doneFirst ? move : done);
            order.finished("first");
            runs("second", doneFirst ? move : done);
            order.finished("second");
        }
    }

    @Test
    void twoSavesThatOnlyReadANameRunTogether() {
        final Names one = new Names(Set.of("a"), Set.of("x"));
        final Names two = new Names(Set.of("b"), Set.of("x"));
        admitted("one", one);
        admitted("two", two);

        runs("one", one);
        runs("two", two);
    }

    // ------------------------------------------------------------------ places

    @Test
    void aRunningSaveThatGrewWaitsAtItsOldPlaceAndHoldsNothing() {
        admitted("first", writes("a"));
        admitted("second", writes("b"));
        admitted("third", writes("a", "c"));
        runs("first", writes("a"));
        runs("second", writes("b"));

        assertThat(order.grown("first", writes("a", "b")))
                .as("the save that came out larger")
                .isEqualTo(Answer.WAITING);

        waits("first", writes("a", "b"));
        waits("third", writes("a", "c"));
        order.finished("second");
        assertThat(ready(NOW, "first", "second", "third"))
                .as("the old place, ahead of the third")
                .containsExactly("first");
        runs("first", writes("a", "b"));
    }

    @Test
    void aSaveAskedForByNameIsReadyOnlyWhileItWaitsAndNothingHoldsItBack() {
        // Harm: the worker takes a save that runs already or has left, or never the one it may.
        admitted("first", writes("a"));
        admitted("second", writes("a"));
        admitted("other", writes("b"));
        assertThat(ready(NOW, "first", "second", "other", "unknown"))
                .as("the second is behind the first")
                .containsExactly("first", "other");

        runs("first", writes("a"));
        assertThat(ready(NOW, "first", "second", "other")).containsExactly("other");

        order.limited("first", LATER, null);
        assertThat(ready(NOW, "first", "second", "other")).containsExactly("other");
        assertThat(ready(LATER, "first", "second", "other")).containsExactly("first", "other");
    }

    @Test
    void aSaveWaitingForTheRateKeepsItsPlaceAndStartsNoEarlierThanTold() {
        admitted("first", writes("a"));
        admitted("second", writes("a"));
        admitted("other", writes("b"));
        runs("first", writes("a"));

        assertThat(order.limited("first", LATER, null)).isEqualTo(Answer.WAITING);

        waits("first", writes("a"));
        waits("second", writes("a"));
        runs("other", writes("b"));
        assertThat(order.start("first", writes("a"), LATER))
                .as("once the rate allows it")
                .isEqualTo(Answer.RUNNING);
    }

    @Test
    void aSaveLookedUpKeepsItsNamesAndOneThatLeftEntersAsNew() {
        admitted("first", writes("a"));
        runs("first", writes("a"));
        admitted("second", writes("a"));
        waits("second", writes("a"));

        assertThat(order.finished("first")).as("held for a person, so it leaves").isTrue();
        admitted("first", writes("a"));

        assertThat(ready(NOW, "first", "second"))
                .as("the one sent again is behind")
                .containsExactly("second");
    }

    @Test
    void aRunningSaveIsNeitherStartedNorAdmittedAgain() {
        admitted("first", writes("a"));
        runs("first", writes("a"));

        assertThatThrownBy(() -> order.start("first", writes("a", "b"), NOW))
                .as("a running save never grows")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> order.admit("first", writes("a"), null))
                .as("one id, one save")
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ bounds and the close

    @Test
    void oneSaveMoreThanMayWaitIsBusyAndARunningOneIsNotCounted() {
        final SaveOrder small = new SaveOrder(2);
        small.admit("first", writes("a"), null);
        small.start("first", writes("a"), NOW);
        small.admit("second", writes("a"), null);
        small.admit("third", writes("a"), null);

        assertThat(small.admit("fourth", writes("b"), null)).isEqualTo(Answer.BUSY);
        small.finished("third");
        assertThat(small.admit("fourth", writes("b"), null))
                .as("once one left")
                .isEqualTo(Answer.WAITING);
    }

    @Test
    void aSaveWhoseWaitIsOverIsBusyAndHoldsNobodyBack() {
        order.admit("first", writes("a"), null);
        order.admit("second", writes("a", "b"), LATER);
        order.admit("third", writes("b"), null);
        runs("first", writes("a"));
        waits("second", writes("a", "b"));

        assertThat(order.start("second", writes("a", "b"), LATER)).isEqualTo(Answer.BUSY);

        runs("third", writes("b"));
    }

    @Test
    void aSaveThatComesOutLargerAFourthTimeIsBusyAndLeaves() {
        // Harm: a save that grows with each look at the board is judged for ever.
        admitted("holder", writes("x"));
        runs("holder", writes("x"));
        admitted("save", writes("a"));
        runs("save", writes("a"));

        assertThat(order.grown("save", writes("a", "b"))).as("once").isEqualTo(Answer.WAITING);
        waits("save", writes("a", "b", "x"));
        waits("save", writes("a", "b", "x"));
        waits("save", writes("a", "b", "c", "x"));
        assertThat(order.start("save", writes("a", "b", "c", "d", "x"), NOW))
                .as("the fourth time; the same names again counted nothing")
                .isEqualTo(Answer.BUSY);

        admitted("next", writes("a"));
        runs("next", writes("a"));
    }

    @Test
    void aCloseAnswersEveryWaitingSaveAndNoneIsAdmittedAfterIt() {
        // Harm: a caller waits for a turn that never comes once the project is closed.
        admitted("grows", writes("a"));
        admitted("limited", writes("b"));
        admitted("ends", writes("c"));
        admitted("second", writes("a"));
        admitted("third", writes("a"));
        runs("grows", writes("a"));
        runs("limited", writes("b"));
        runs("ends", writes("c"));

        assertThat(order.close()).as("each that waited").containsExactly("second", "third");

        assertThat(order.admit("late", writes("z"), null)).isEqualTo(Answer.CLOSED);
        assertThat(order.start("second", writes("a"), NOW)).isEqualTo(Answer.CLOSED);
        assertThat(order.grown("grows", writes("a", "b"))).isEqualTo(Answer.CLOSED);
        assertThat(order.limited("limited", LATER, null)).isEqualTo(Answer.CLOSED);
        assertThat(order.finished("ends")).as("a running one ends as ever").isTrue();
        assertThat(ready(LATER, "second", "third", "grows", "limited", "ends"))
                .as("nothing is left to start")
                .isEmpty();
    }
}
