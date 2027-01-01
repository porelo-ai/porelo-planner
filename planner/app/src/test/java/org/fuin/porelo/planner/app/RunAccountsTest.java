package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** What ended runs hand to the saves. Harm: a run's figures are lost, or given to no issue. */
class RunAccountsTest {

    private static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");

    private final List<TaskRecord> recorded = new ArrayList<>();
    private final List<Instant> asked = new ArrayList<>();
    private final List<CommandGroup> saved = new ArrayList<>();
    private final AccountedInMemory kept = new AccountedInMemory();
    private boolean refusing;

    @Test
    void anEndedRunIsHandedToEachIssueItWorkedOnce() {
        final RunAccounts accounts = accounts();
        recorded.add(record("box-1", 60, 1, 90L, "own#1", "OWN#2", "gone#9"));

        accounts.pass("project");
        accounts.pass("project");

        assertThat(saved).as("one group, though the run was read twice").hasSize(1);
        assertThat(figures())
                .as("the issues the board holds, by its own ids")
                .extracting(Command.AddFigures::issue)
                .containsExactly("own#1", "own#2");
        final Command.AddFigures first = figures().getFirst();
        assertThat(first.figures().minutes()).as("a third of the hour").isEqualTo(20.0);
        assertThat(first.figures().run()).as("its run").isEqualTo(1);
        assertThat(first.figures().taskTokens()).as("the whole task's").isEqualTo(90L);
        assertThat(saved.getFirst().needs().values())
                .as("an issue that refuses keeps no other's figures back")
                .allMatch(List::isEmpty);
    }

    @Test
    void aRunGoingOnIsTakenOnceItEnded() {
        // Harm: a long task's figures never reach its issue, as it was read while it ran.
        final RunAccounts accounts = accounts();
        recorded.add(running("box-1"));
        accounts.pass("project");
        assertThat(saved).as("nothing of a task that runs").isEmpty();

        recorded.set(0, record("box-1", 60, 1, 90L, "own#1"));
        accounts.pass("project");

        assertThat(figures()).as("its end").hasSize(1);
    }

    @Test
    void aRunThatWasNotTakenIsTakenByTheNextPass() {
        // Harm: a save refused while the tracker is away loses the run for good.
        final RunAccounts accounts = accounts();
        recorded.add(record("box-1", 60, 1, 90L, "own#1"));
        refusing = true;
        assertThatThrownBy(() -> accounts.pass("project"))
                .as("the follower tries again")
                .isInstanceOf(IllegalStateException.class);

        refusing = false;
        accounts.pass("project");

        assertThat(figures()).as("handed over after all").hasSize(1);
    }

    @Test
    void aNewStartReadsOnFromTheLastEndAndOneWithNothingKeptADayBack() {
        // Harm: a stop of the planner loses the runs that ended meanwhile.
        accounts().pass("project");
        assertThat(asked.getLast()).as("nothing kept").isEqualTo(NOW.minus(RunAccounts.FIRST));
        recorded.add(record("box-1", 60, 1, 90L, "own#1"));
        accounts().pass("project");

        accounts().pass("project");

        assertThat(asked.getLast())
                .as("a little before the last end, whatever the time is")
                .isEqualTo(recorded.getFirst().endedAt().minus(RunAccounts.AGAIN));
    }

    @Test
    void theNextRunOfATaskIsHandedOverToo() {
        // Harm: a rework in a task that stands adds nothing to its issue.
        final RunAccounts accounts = accounts();
        recorded.add(record("box-1", 60, 1, 90L, "own#1"));
        accounts.pass("project");
        recorded.set(0, record("box-1", 120, 2, 150L, "own#1"));

        accounts.pass("project");

        assertThat(figures())
                .as("both runs")
                .extracting(each -> each.figures().run())
                .containsExactly(1, 2);
        assertThat(figures())
                .as("under the same task, so the issue tells what is new")
                .extracting(each -> each.figures().task())
                .containsOnly(figures().getFirst().figures().task());
    }

    /**
     * The planner's start with a run that ended while it was away, no task of the project listed
     * any more.
     *
     * @param openedFirst whether the project is open before porelod's first list comes
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRunThatEndedWhileThePlannerWasAwayIsCountedOnceInEitherOrderOfTheStart(
            final boolean openedFirst) throws Exception {
        // Harm: the run is added to no issue until another task of the project changes.
        recorded.add(record("box-1", 60, 1, 90L, "own#1"));
        final RunAccounts accounts = accounts();
        final Set<String> open = ConcurrentHashMap.newKeySet();
        final CountDownLatch list = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        final BlockingQueue<String> passed = new LinkedBlockingQueue<>();
        final PoreloCalls calls =
                new ScriptedPorelo() {
                    @Override
                    public Map<String, Object> call(
                            final String method,
                            final Map<String, Object> parameters,
                            final Duration limit) {
                        return Map.of("line", "");
                    }

                    @Override
                    public void follow(
                            final String method,
                            final Map<String, Object> parameters,
                            final Predicate<Map<String, Object>> reply) {
                        try {
                            list.await();
                            reply.test(Map.of("tasks", List.of()));
                            passed.add("list");
                            end.await();
                        } catch (final InterruptedException stopped) {
                            throw new TaskRecords.Unanswered("stopped", stopped);
                        }
                    }
                };
        final TaskWatch watch =
                new TaskWatch(
                        calls,
                        (project, since) -> List.of(),
                        Set::of,
                        open::contains,
                        accounts::pass,
                        (keys, anew) -> {},
                        line -> {},
                        Duration.ofMillis(5),
                        Duration.ofMillis(20));
        try {
            watch.start();
            if (openedFirst) {
                open.add("project");
                watch.opened("project");
                list.countDown();
                assertThat(passed.poll(5, TimeUnit.SECONDS)).as("the first list").isNotNull();
            } else {
                list.countDown();
                assertThat(passed.poll(5, TimeUnit.SECONDS)).as("the first list").isNotNull();
                open.add("project");
                watch.opened("project");
            }
        } finally {
            end.countDown();
            watch.close();
        }

        assertThat(figures()).as("the run, once").hasSize(1);
    }

    private List<Command.AddFigures> figures() {
        return saved.stream()
                .flatMap(group -> group.commands().stream())
                .map(Command.AddFigures.class::cast)
                .toList();
    }

    private RunAccounts accounts() {
        final TaskRecords records =
                (project, since) -> {
                    asked.add(since);
                    return List.copyOf(recorded);
                };
        final RunAccounts.Target target =
                new RunAccounts.Target() {
                    @Override
                    public Board board(final String project) {
                        return RunAccountsTest.board();
                    }

                    @Override
                    public void save(final String project, final CommandGroup group) {
                        if (refusing) {
                            throw new IllegalStateException("the tracker is away");
                        }
                        saved.add(group);
                    }
                };
        return new RunAccounts(records, target, kept, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static TaskRecord record(
            final String task,
            final int minutes,
            final int runs,
            final @Nullable Long tokens,
            final String... issues) {
        final Instant started = NOW.minusSeconds(3 * 3600);
        return new TaskRecord(
                        task,
                        task,
                        "project",
                        null,
                        List.of(issues),
                        started,
                        started.plusSeconds(60L * minutes),
                        TaskRecord.End.DONE,
                        List.of())
                .withRuns(new TaskRecord.Runs(runs, tokens));
    }

    private static TaskRecord running(final String task) {
        return new TaskRecord(
                task,
                task,
                "project",
                null,
                List.of("own#1"),
                NOW.minusSeconds(3 * 3600),
                null,
                null,
                List.of());
    }

    private static Board board() {
        return new Board(
                new Revision("r1"),
                new Workflow(List.of("Backlog", "Finished"), List.of(), List.of("Finished")),
                List.of(),
                List.of(issue("own#1"), issue("own#2")),
                ProjectRepository.named(List.of("own")),
                List.of(),
                false);
    }

    private static Issue issue(final String id) {
        return new Issue(
                id,
                "own",
                "An issue",
                "Backlog",
                "M",
                List.of(),
                null,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                null,
                null);
    }
}
