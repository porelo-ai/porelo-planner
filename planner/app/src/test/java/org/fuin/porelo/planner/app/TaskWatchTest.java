package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The watch of porelod's tasks over a stream the test gives. */
class TaskWatchTest {

    /** What ends the stream as a daemon that went away does. */
    private static final Map<String, Object> BROKEN = Map.of("broken", true);

    /** What ends the stream as a daemon that ended its replies does. */
    private static final Map<String, Object> ENDED = Map.of("ended", true);

    private final BlockingQueue<Map<String, Object>> replies = new LinkedBlockingQueue<>();

    private final BlockingQueue<String> told = new LinkedBlockingQueue<>();

    private final BlockingQueue<Map.Entry<Map<String, Set<String>>, Boolean>> listed =
            new LinkedBlockingQueue<>();

    private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();

    private final BlockingQueue<Instant> looks = new LinkedBlockingQueue<>();

    private volatile List<TaskRecord> kept = List.of();

    private final PoreloCalls calls =
            new ScriptedPorelo() {
                @Override
                public Map<String, Object> call(
                        final String method,
                        final Map<String, Object> parameters,
                        final Duration limit) {
                    return Map.of("line", "services=2.0");
                }

                @Override
                public void follow(
                        final String method,
                        final Map<String, Object> parameters,
                        final Predicate<Map<String, Object>> reply) {
                    try {
                        while (true) {
                            final Map<String, Object> next =
                                    java.util.Objects.requireNonNull(
                                            replies.poll(30, java.util.concurrent.TimeUnit.SECONDS),
                                            "no reply within 30 s");
                            if (next == BROKEN) {
                                throw new TaskRecords.Unanswered("porelod does not answer Watch");
                            }
                            if (next == ENDED || !reply.test(next)) {
                                return;
                            }
                        }
                    } catch (final InterruptedException stopped) {
                        throw new TaskRecords.Unanswered("stopped", stopped);
                    }
                }
            };

    private final TaskWatch watch =
            new TaskWatch(
                    calls,
                    (project, since) -> {
                        looks.add(since);
                        return kept;
                    },
                    () -> Set.of("followed"),
                    project -> !project.equals("ungiven"),
                    told::add,
                    (keys, anew) -> listed.add(Map.entry(keys, anew)),
                    lines::add,
                    Duration.ofMillis(5),
                    Duration.ofMillis(20));

    @AfterEach
    void close() {
        watch.close();
    }

    private static Map<String, Object> list(final Map<?, ?>... rows) {
        return Map.of("tasks", List.of(rows));
    }

    private static Map<String, Object> row(
            final String name, final String project, final String member, final Object value) {
        return Map.of("name", name, "project", project, member, value);
    }

    private static Object value(final String member) {
        return switch (member) {
            case "ended" -> Map.of("at", "2026-12-01T00:00:00Z");
            case "recordUpdatedAt" -> "2026-12-01T00:00:00Z";
            default -> 9;
        };
    }

    private String next() throws InterruptedException {
        return told.poll(5, TimeUnit.SECONDS);
    }

    private static void until(final String what, final BooleanSupplier held)
            throws InterruptedException {
        for (int i = 0; i < 1000 && !held.getAsBoolean(); i++) {
            Thread.sleep(5);
        }
        assertThat(held.getAsBoolean()).as(what).isTrue();
    }

    @Test
    void theFirstListIsAChangeOfEverythingAndEachLaterChangeOfItsProject() throws Exception {
        // Harm: a run's report or place that reaches the board a minute late or never.
        watch.start();
        replies.add(list(row("a", "one", "reports", 0)));
        assertThat(Set.of(next(), next())).as("the first list").containsOnly("followed", "one");
        assertThat(lines.poll(5, TimeUnit.SECONDS)).as("the limits").isEqualTo("services=2.0");

        replies.add(list(row("a", "one", "reports", 0)));
        for (final String member : List.of("reports", "recordUpdatedAt", "ended", "held")) {
            replies.add(list(row("a", "one", member, value(member))));
            assertThat(next()).as("the changed %s", member).isEqualTo("one");
        }
        replies.add(list(row("a", "one", "held", 9), row("b", "two", "reports", 0)));
        assertThat(next()).as("a new task").isEqualTo("two");
        replies.add(list(row("a", "one", "held", 9)));
        assertThat(next()).as("a vanished task").isEqualTo("two");
        assertThat(told).as("nothing else told").isEmpty();
    }

    @Test
    void theRecordsAreReadOncePorelodFirstAnsweredAndStayReadWhenItGoesAway() throws Exception {
        // Harm: a plan starts tasks before the planner read what Porelo runs, or stops for good
        // when porelod is restarted.
        assertThat(watch.answeredOnce()).as("nothing read before the watch").isFalse();
        watch.start();
        assertThat(watch.answeredOnce()).as("nothing read before porelod answers").isFalse();

        replies.add(list(row("a", "one", "reports", 0)));
        until("read after the first answer", watch::answeredOnce);
        replies.add(BROKEN);
        until("porelod is no longer followed", () -> !watch.answers());

        assertThat(watch.answeredOnce()).as("still read once porelod went away").isTrue();
    }

    @Test
    void aHoldSetOrLiftedOnTheWatchIsAChangeOfEveryProject() throws Exception {
        // Harm: offers kept under a hold that wait for another change to be tried after its lift.
        final Map<String, Object> emergency =
                Map.of("kind", "emergency", "id", "e1", "since", "", "by", "person:cli");
        watch.start();
        replies.add(
                Map.of("tasks", List.of(row("a", "one", "reports", 0)), "startsHeld", List.of()));
        assertThat(Set.of(next(), next())).as("the first list").containsOnly("followed", "one");

        replies.add(
                Map.of(
                        "tasks",
                        List.of(row("a", "one", "reports", 0)),
                        "startsHeld",
                        List.of(emergency)));
        assertThat(Set.of(next(), next())).as("a hold set").containsOnly("followed", "one");

        replies.add(
                Map.of("tasks", List.of(row("a", "one", "reports", 0)), "startsHeld", List.of()));
        assertThat(Set.of(next(), next())).as("a hold lifted").containsOnly("followed", "one");

        replies.add(
                Map.of("tasks", List.of(row("a", "one", "reports", 0)), "startsHeld", List.of()));
        replies.add(
                Map.of("tasks", List.of(row("a", "one", "reports", 1)), "startsHeld", List.of()));
        assertThat(next()).as("holds that stay are no change").isEqualTo("one");
        assertThat(told).as("nothing else told").isEmpty();
    }

    @Test
    void aUsageLimitChangedOnTheWatchIsAChangeOfEveryProject() throws Exception {
        // Harm: a plan held by a usage limit that never goes on by itself once the limit ends.
        final Map<String, Object> limit =
                Map.of("agent", "claude", "provider", "anthropic", "since", "");
        watch.start();
        replies.add(account(List.of()));
        assertThat(Set.of(next(), next())).as("the first list").containsOnly("followed", "one");

        replies.add(account(List.of(limit)));
        assertThat(Set.of(next(), next())).as("a limit reached").containsOnly("followed", "one");

        replies.add(account(List.of()));
        assertThat(Set.of(next(), next())).as("a limit lifted").containsOnly("followed", "one");

        replies.add(account(List.of()));
        replies.add(
                Map.of(
                        "tasks",
                        List.of(row("a", "one", "reports", 1)),
                        "startsHeld",
                        List.of(),
                        "usageReached",
                        List.of()));
        assertThat(next()).as("what stays is no change").isEqualTo("one");
        assertThat(told).as("nothing else told").isEmpty();
    }

    private static Map<String, Object> account(final List<Object> usage) {
        return Map.of(
                "tasks",
                List.of(row("a", "one", "reports", 0)),
                "startsHeld",
                List.of(),
                "usageReached",
                usage);
    }

    @Test
    void aBrokenOrEndedStreamIsFollowedAnewAndTakenAsAChangeOfEverything() throws Exception {
        // Harm: a planner that stops seeing its tasks once porelod was restarted, or shows porelod
        // as answering while it does not.
        assertThat(watch.answers()).as("before the first list").isFalse();
        watch.start();
        for (final Map<String, Object> end : List.of(BROKEN, ENDED)) {
            replies.add(list());
            assertThat(next()).as("each first list").isEqualTo("followed");
            until("porelod answers", watch::answers);
            replies.add(end);
            until("porelod does not answer", () -> !watch.answers());
        }
        replies.add(list());
        assertThat(next()).as("the last first list").isEqualTo("followed");
    }

    @Test
    void aVanishedTaskIsToldOfOnceItsRecordHasItsEndAndNeverTakenAsEndedBefore() throws Exception {
        // Harm: a removed task's end that is read a minute late, or a task not listed taken as one
        // that ended.
        watch.start();
        replies.add(list(row("a", "one", "reports", 0)));
        next();
        next();
        replies.add(list());
        assertThat(next()).as("the vanished row").isEqualTo("one");
        for (int i = 0; i < TaskWatch.MOST_LOOKS; i++) {
            assertThat(looks.poll(5, TimeUnit.SECONDS)).as("look %s", i).isNotNull();
        }
        assertThat(looks.poll(100, TimeUnit.MILLISECONDS)).as("one look more").isNull();
        assertThat(told).as("no end told").isEmpty();

        replies.add(list(row("a", "one", "reports", 0)));
        assertThat(next()).as("listed again").isEqualTo("one");
        kept = List.of(ended());
        replies.add(list());
        assertThat(next()).as("the vanished row").isEqualTo("one");
        assertThat(next()).as("its record's end").isEqualTo("one");
    }

    @Test
    void aProjectOpenedAfterTheFirstListIsToldOfThen() throws Exception {
        // Harm: a run that ended while the planner was away is added to no issue until some other
        // task of the project changes, which may be never.
        watch.start();
        replies.add(list());
        assertThat(next()).as("the first list").isEqualTo("followed");

        watch.opened("late");

        assertThat(next()).as("the project opened after it").isEqualTo("late");
        watch.opened("ungiven");
        assertThat(told.poll(100, TimeUnit.MILLISECONDS)).as("one dropped meanwhile").isNull();
    }

    @Test
    void aProjectOpenedWhilePorelodIsAwayIsToldOfWithTheNextFirstList() throws Exception {
        // Harm: with none of its tasks listed any more, what its last run took is added to no
        // issue.
        watch.opened("early");
        assertThat(told.poll(100, TimeUnit.MILLISECONDS)).as("before porelod answers").isNull();

        watch.start();
        replies.add(list());

        assertThat(Set.of(next(), next()))
                .as("the first list")
                .containsExactlyInAnyOrder("followed", "early");
    }

    @Test
    void aProjectThePlannerWasNotGivenIsNeitherToldOfNorRead() throws Exception {
        // Harm: another project's tasks crowd out the looks for the planner's own.
        watch.start();
        replies.add(list(row("a", "ungiven", "reports", 0), row("b", "one", "reports", 0)));
        assertThat(Set.of(next(), next())).containsOnly("followed", "one");
        replies.add(list(row("b", "one", "reports", 0)));
        assertThat(looks.poll(100, TimeUnit.MILLISECONDS)).as("a look").isNull();
        assertThat(told).as("told of").isEmpty();
    }

    @Test
    void aClosedWatchEndsItsThreadAndTellsNothingMore() throws Exception {
        // Harm: a planner that does not stop because its watch waits for ever.
        watch.start();
        replies.add(list());
        next();
        watch.close();
        until("not answering", () -> !watch.answers());
        replies.add(list(row("a", "one", "reports", 0)));
        assertThat(told.poll(100, TimeUnit.MILLISECONDS)).as("told after the end").isNull();
    }

    @Test
    void aListThatCameAsTheWatchWasClosedTellsNothing() throws Exception {
        // Harm: a project is read for a planner that is already stopping.
        final CountDownLatch following = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final BlockingQueue<Boolean> goesOn = new LinkedBlockingQueue<>();
        final PoreloCalls late =
                new ScriptedPorelo() {
                    @Override
                    public Map<String, Object> call(
                            final String method,
                            final Map<String, Object> parameters,
                            final Duration limit) {
                        return Map.of();
                    }

                    @Override
                    public void follow(
                            final String method,
                            final Map<String, Object> parameters,
                            final Predicate<Map<String, Object>> reply) {
                        following.countDown();
                        // A reply read just as the close came: its interrupt is not seen in time.
                        while (closed.getCount() > 0) {
                            Thread.onSpinWait();
                        }
                        goesOn.add(reply.test(list(row("a", "one", "reports", 0))));
                    }
                };
        final TaskWatch closing =
                new TaskWatch(
                        late,
                        (project, since) -> kept,
                        () -> Set.of("followed"),
                        project -> true,
                        told::add,
                        (keys, anew) -> {},
                        lines::add,
                        Duration.ofMillis(5),
                        Duration.ofMillis(20));
        closing.start();
        assertThat(following.await(5, TimeUnit.SECONDS)).as("followed").isTrue();
        closing.close();
        closed.countDown();

        assertThat(goesOn.poll(5, TimeUnit.SECONDS)).as("goes on").isFalse();
        assertThat(told).as("told after the end").isEmpty();
        assertThat(closing.answers()).as("answers").isFalse();
    }

    @Test
    void eachListGivesItsKeysAndTheFirstOfEachConnectionSaysSo() throws Exception {
        // Harm: a task that went while porelod was away is never known to be gone, so what its plan
        // needed is held for ever.
        watch.start();
        replies.add(list(row("a", "one", "callerKey", "o1"), row("b", "one", "reports", 0)));
        replies.add(list());
        replies.add(BROKEN);
        replies.add(list());

        for (final Map.Entry<Map<String, Set<String>>, Boolean> expected :
                List.of(
                        Map.entry(Map.of("one", Set.of("", "o1")), true),
                        Map.entry(Map.<String, Set<String>>of(), false),
                        Map.entry(Map.<String, Set<String>>of(), true))) {
            assertThat(listed.poll(5, TimeUnit.SECONDS)).as("the next list").isEqualTo(expected);
        }
    }

    private static TaskRecord ended() {
        return new TaskRecord(
                "a",
                "a",
                "one",
                "one",
                List.of(),
                Instant.parse("2026-11-02T10:00:00Z"),
                Instant.parse("2026-11-02T12:00:00Z"),
                TaskRecord.End.DONE,
                List.of(),
                Role.Workspace.OWN,
                null,
                null);
    }

    @Test
    void eachWholeListIsHandedOnBeforeAnythingIsToldOfIt() throws Exception {
        // Harm: a plan's watch judges a task by the list before the one that says it works.
        final BlockingQueue<Integer> seen = new LinkedBlockingQueue<>();
        final TaskWatch handing =
                new TaskWatch(
                        calls,
                        (project, since) -> kept,
                        () -> Set.of(),
                        project -> true,
                        project -> told.add(project + " after " + seen.size()),
                        (keys, anew) -> {},
                        lines::add,
                        Duration.ofMillis(5),
                        Duration.ofMillis(20),
                        answer -> seen.add(answer.tasks().size()));
        try (handing) {
            handing.start();
            replies.add(list(row("a", "one", "reports", 0)));
            assertThat(next()).isEqualTo("one after 1");
            replies.add(list(row("a", "one", "reports", 1)));
            assertThat(next()).isEqualTo("one after 2");
        }
    }
}
