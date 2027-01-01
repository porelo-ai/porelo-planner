package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.StoreException;
import org.junit.jupiter.api.Test;

/** A run's figures saved while the tracker refuses a part of what one request carries. */
class RunFiguresSaveTest {

    private final TrackerBoards boards = new TrackerBoards();

    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    private final TrackerStore store = store();

    private TrackerStore store() {
        boards.clock = () -> now;
        return (TrackerStore) boards.store();
    }

    private CommandWritten write(final Command command) {
        final List<Command> all = List.of(command);
        return store.write(store.judgment(new CommandGroup("group", all)), all)
                .commands()
                .getFirst();
    }

    private static Command figures(final String task) {
        return new Command.AddFigures(
                "figures-" + task,
                TrackerBoards.ISSUE_ID,
                new org.fuin.porelo.planner.store.RunFigures(task, 1, 12.5, 0, 1, 100L));
    }

    /** The issue's figures at the tracker, by field; none when it has none. */
    private Map<String, Integer> sums() {
        final Map<String, Integer> sums = new java.util.TreeMap<>();
        boards.memory
                .read(new View.Issues(boards.issue))
                .issue(boards.issue)
                .orElseThrow()
                .fields()
                .forEach(
                        (name, value) -> {
                            if (value
                                    instanceof
                                    org.fuin.porelo.issues.api.model.FieldValue.Number number) {
                                sums.put(name.value(), number.value().intValue());
                            }
                        });
        return sums;
    }

    private List<String> comments() {
        return boards.memory.copyOf(boards.issue).comments;
    }

    /** Saves, a limit's refusal of the whole save taken as its outcome too. */
    private boolean stands(final Command command) {
        // Each try comes once the wait the tracker asked for is over.
        now = now.plusSeconds(3600);
        try {
            final CommandWritten told = write(command);
            return told instanceof CommandWritten.Done || told instanceof CommandWritten.Unchanged;
        } catch (final StoreException.RateLimited limited) {
            return false;
        }
    }

    @Test
    void aRunWhoseCommentTheTrackerRefusesAddsNothingHoweverOftenItIsTried() {
        // Harm: GitHub limits comments and takes the fields, so each try adds the run to the
        // issue's minutes, tokens and stages again, and every estimate rests on them.
        store.board();
        boards.refuses =
                one -> one instanceof org.fuin.porelo.issues.api.command.Command.AddComment;

        for (int i = 0; i < 3; i++) {
            assertThat(stands(figures("a"))).as("try %s told as saved", i).isFalse();
        }
        assertThat(sums()).as("the sums while no comment stands").isEmpty();

        boards.refuses = one -> false;
        assertThat(stands(figures("a"))).as("once comments are taken").isTrue();
        assertThat(sums())
                .as("the run once")
                .isEqualTo(Map.of("Minutes", 12, "Stages", 1, "Tokens", 100));
        assertThat(comments()).as("its one comment").hasSize(1);
    }

    @Test
    void aRunWhoseSumsTheTrackerRefusesIsAddedOnceByTheNextTry() {
        // Harm: the comment stands, so the run reads as counted and its work is gone; or the next
        // try writes a second comment and adds it twice.
        store.board();
        boards.refuses = one -> one instanceof org.fuin.porelo.issues.api.command.Command.SetField;

        for (int i = 0; i < 3; i++) {
            assertThat(stands(figures("a"))).as("try %s told as saved", i).isFalse();
        }
        assertThat(comments()).as("one comment for the tries").hasSize(1);
        assertThat(sums()).as("the sums while fields are refused").isEmpty();

        boards.refuses = one -> false;
        assertThat(stands(figures("a"))).as("once fields are taken").isTrue();
        assertThat(stands(figures("a"))).as("sent again").isTrue();
        assertThat(sums())
                .as("the run once")
                .isEqualTo(Map.of("Minutes", 12, "Stages", 1, "Tokens", 100));
        assertThat(comments()).as("its one comment").hasSize(1);
    }

    @Test
    void aLimitMetByTheSumsKeepsItsWaitForTheNextTry() {
        // Harm: the save ends refused instead of waiting, so the run's sums are never written.
        store.board();
        boards.refuses = one -> one instanceof org.fuin.porelo.issues.api.command.Command.SetField;

        final CommandWritten told = write(figures("a"));

        assertThat(told).as("the comment alone").isInstanceOf(CommandWritten.Partly.class);
        assertThat(((CommandWritten.Partly) told).why().getCause())
                .as("why the rest waits")
                .isInstanceOf(StoreException.RateLimited.class);
    }

    private void personSets(final String field, final int value) {
        boards.memory.asPerson(
                boards.issue,
                entry ->
                        entry.fields.put(
                                new org.fuin.porelo.issues.api.model.FieldName(field),
                                new org.fuin.porelo.issues.api.model.FieldValue.Number(
                                        java.math.BigDecimal.valueOf(value))));
    }

    @Test
    void aRunLeftWithoutItsSumsIsCountedBesideTheNextOneWhileFieldsAreRefused() {
        // Harm: the next run's comment names sums that never reached the issue, so both runs read
        // as counted and their work is gone for good.
        store.board();
        boards.refuses = one -> one instanceof org.fuin.porelo.issues.api.command.Command.SetField;
        assertThat(stands(figures("a"))).as("the first run").isFalse();
        assertThat(stands(figures("b"))).as("the second run").isFalse();

        boards.refuses = one -> false;
        assertThat(stands(figures("b"))).as("once fields are taken").isTrue();

        assertThat(sums())
                .as("both runs")
                .isEqualTo(Map.of("Minutes", 25, "Stages", 2, "Tokens", 200));
        assertThat(comments()).as("a comment for each").hasSize(2);
    }

    @Test
    void anIssueAPersonChangesBetweenTheCommentAndTheSumsIsWrittenByTheNextTry() {
        // Harm: the save ends held for a person, so the run is never counted; or the sums are
        // written over what the person set.
        store.board();
        boards.beforeExecute.set(() -> boards.beforeExecute.set(() -> personSets("VM minutes", 7)));

        final CommandWritten told = write(figures("a"));

        assertThat(told).as("sent again").isInstanceOf(CommandWritten.NotSent.class);
        assertThat(((CommandWritten.NotSent) told).why())
                .as("why")
                .isInstanceOf(StoreException.Unreachable.class);
        assertThat(stands(figures("a"))).as("the next try").isTrue();
        assertThat(sums())
                .as("the run once, beside the person's value")
                .isEqualTo(Map.of("Minutes", 12, "Stages", 1, "Tokens", 100, "VM minutes", 7));
        assertThat(comments()).as("its one comment").hasSize(1);
    }

    @Test
    void aWaitTheTrackerAsksForHoldsBackTheSumsOfAnotherIssueToo() {
        // Harm: the save writes on inside the wait, and the tracker refuses for longer.
        store.board();
        final List<Command> all =
                List.of(
                        figures("a"),
                        new Command.AddFigures(
                                "figures-story",
                                TrackerBoards.STORY_ID,
                                new org.fuin.porelo.planner.store.RunFigures(
                                        "b", 1, 12.5, 0, 1, 100L)));
        boards.refuses =
                one ->
                        one instanceof org.fuin.porelo.issues.api.command.Command.AddComment comment
                                && comment.id().value().contains("figures-story");

        final List<CommandWritten> told =
                store.write(store.judgment(new CommandGroup("group", all)), all).commands();

        assertThat(comments()).as("the comment taken").hasSize(1);
        assertThat(sums()).as("nothing sent within the wait").isEmpty();
        assertThat(told.getFirst())
                .as("the run waits for its sums")
                .isInstanceOfSatisfying(
                        CommandWritten.Partly.class,
                        partly ->
                                assertThat(partly.why().getCause())
                                        .isInstanceOf(StoreException.RateLimited.class));

        boards.refuses = one -> false;
        assertThat(stands(figures("a"))).as("after the wait").isTrue();
        assertThat(sums())
                .as("the run once")
                .isEqualTo(Map.of("Minutes", 12, "Stages", 1, "Tokens", 100));
    }
}
