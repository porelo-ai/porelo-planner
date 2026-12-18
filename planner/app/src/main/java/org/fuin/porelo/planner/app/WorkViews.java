package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import org.fuin.porelo.planner.app.answers.Phase;
import org.fuin.porelo.planner.app.answers.RuleBreach;
import org.fuin.porelo.planner.app.answers.State;
import org.fuin.porelo.planner.app.answers.Tracker;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.WorkRules;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/** Maps a board with its workflow and work rules to the contract records without HTTP. */
final class WorkViews {
    private WorkViews() {}

    static Tracker tracker(final org.fuin.porelo.planner.store.Tracker tracker) {
        return new Tracker(
                switch (tracker.kind()) {
                    case GITHUB -> Tracker.KindEnum.GITHUB;
                    case LOCAL -> Tracker.KindEnum.LOCAL;
                },
                tracker.items(),
                tracker.defaultItems());
    }

    /**
     * How current a board answered is: when its source confirmed it, and why the last look at the
     * source failed.
     *
     * @param confirmedAt when the source confirmed the board, or null while it is an unconfirmed
     *     picture
     * @param lookFailure why the last look failed, or null after one that answered
     */
    record Freshness(
            java.time.@org.jspecify.annotations.Nullable Instant confirmedAt,
            org.fuin.porelo.planner.app.answers.@org.jspecify.annotations.Nullable LookFailure
                    lookFailure) {

        /**
         * What a store says of a board it answered.
         *
         * @param store the store
         * @param board the board
         * @return its freshness
         */
        static Freshness of(
                final org.fuin.porelo.planner.store.PlanningStore store, final Board board) {
            return new Freshness(
                    store.confirmedAt(board).orElse(null),
                    store.lookFailure().map(Freshness::answer).orElse(null));
        }

        private static org.fuin.porelo.planner.app.answers.LookFailure answer(
                final org.fuin.porelo.planner.store.LookFailure failure) {
            return new org.fuin.porelo.planner.app.answers.LookFailure(
                    switch (failure.kind()) {
                        case RATE_LIMITED ->
                                org.fuin.porelo.planner.app.answers.LookFailure.KindEnum
                                        .RATE_LIMITED;
                        case UNREACHABLE ->
                                org.fuin.porelo.planner.app.answers.LookFailure.KindEnum
                                        .UNREACHABLE;
                        case REFUSED ->
                                org.fuin.porelo.planner.app.answers.LookFailure.KindEnum.REFUSED;
                    },
                    failure.message().length() > MESSAGE
                            ? failure.message().substring(0, MESSAGE)
                            : failure.message(),
                    failure.retryAt() == null ? null : failure.retryAt().toString());
        }
    }

    /** The longest message of a failed look the contract lets through. */
    private static final int MESSAGE = 1000;

    /** Maps the project's workflow, its work rules checked. */
    static org.fuin.porelo.planner.app.answers.Workflow workflowOf(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final Freshness freshness) {
        final Workflow workflow = board.workflow();
        final WorkRules.Checked checked = WorkRules.check(workflow, board.work());
        final List<org.fuin.porelo.planner.app.answers.WorkRule> work = new ArrayList<>();
        checked.rules().forEach((state, rule) -> work.add(rule(state, rule)));
        return new org.fuin.porelo.planner.app.answers.Workflow(
                board.revision().value(),
                freshness.confirmedAt() == null ? null : freshness.confirmedAt().toString(),
                freshness.lookFailure(),
                tracker(tracker),
                workflow.states().stream()
                        .map(
                                state ->
                                        new State(
                                                state,
                                                State.KindEnum.fromValue(kind(workflow, state)),
                                                workflow.measured().contains(state),
                                                workflow.boxes().get(state)))
                        .toList(),
                workflow.phases().stream()
                        .map(phase -> new Phase(phase.name(), phase.states()))
                        .toList(),
                work,
                Stream.concat(board.faults().stream(), checked.faults().stream()).toList(),
                reasons);
    }

    /** Maps the port's fact without treating an unreadable installation as a kind. */
    static org.fuin.porelo.planner.app.answers.Installation installation(
            final Installation.Fact fact) {
        return new org.fuin.porelo.planner.app.answers.Installation(
                org.fuin.porelo.planner.app.answers.Installation.KindEnum.fromValue(
                        fact.kind().name()),
                fact.reason());
    }

    /**
     * Maps a whole board with the minutes left of its issues.
     *
     * @param minutes the minutes left of the board's issues, by id
     */
    static org.fuin.porelo.planner.app.answers.Board boardOf(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final Freshness freshness,
            final List<org.fuin.porelo.planner.app.answers.PendingSave> pendingSaves,
            final Map<String, Double> minutes) {
        final Map<String, String> least = StoryRules.leastPriorities(board);
        return board(
                workflowOf(board, reasons, tracker, freshness),
                board,
                reasons,
                board.stories().stream()
                        .map(
                                story ->
                                        BoardViews.story(
                                                board, story, minutes, least.get(story.id())))
                        .toList(),
                board.unlisted().stream().map(BoardViews::unlistedIssue).toList(),
                StoryRules.of(board).stream().map(WorkViews::ruleBreach).toList(),
                pendingSaves,
                BoardViews.noStory(board, minutes, issue -> true));
    }

    /**
     * The board answer of a board's parts mapped: what the board itself carries beside its rows is
     * mapped here, the rows are given.
     */
    static org.fuin.porelo.planner.app.answers.Board board(
            final org.fuin.porelo.planner.app.answers.Workflow workflow,
            final Board board,
            final boolean reasons,
            final List<org.fuin.porelo.planner.app.answers.Story> stories,
            final List<org.fuin.porelo.planner.app.answers.UnlistedIssue> unlisted,
            final List<RuleBreach> rules,
            final List<org.fuin.porelo.planner.app.answers.PendingSave> pendingSaves,
            final List<org.fuin.porelo.planner.app.answers.Issue> noStory) {
        return new org.fuin.porelo.planner.app.answers.Board(
                workflow.revision(),
                workflow.confirmedAt(),
                workflow.lookFailure(),
                workflow.tracker(),
                board.faults().contains(StoreException.VaultLocked.FAULT) ? Boolean.TRUE : null,
                board.names(),
                board.repositoryWarnings().stream().map(WorkViews::repositoryWarning).toList(),
                workflow.states(),
                workflow.phases(),
                workflow.work(),
                workflow.faults(),
                reasons,
                stories,
                unlisted,
                rules,
                pendingSaves,
                noStory);
    }

    /** A breach of the stories' rules as the board answer carries it. */
    static RuleBreach ruleBreach(final StoryRules.Breach breach) {
        return new RuleBreach(
                breach.item(),
                RuleBreach.RuleEnum.fromValue(breach.rule().spelled()),
                breach.words());
    }

    static String kind(final Workflow workflow, final String state) {
        if (workflow.closed().contains(state)) {
            return "CLOSED";
        }
        if (workflow.working().contains(state)) {
            return "WORKING";
        }
        return state.equals(workflow.review()) ? "REVIEW" : "WAITING";
    }

    static org.fuin.porelo.planner.app.answers.WorkRule rule(
            final String state, final WorkRule rule) {
        return new org.fuin.porelo.planner.app.answers.WorkRule(
                state,
                rule.from(),
                rule.done(),
                rule.then(),
                rule.blocked(),
                org.fuin.porelo.planner.app.answers.WorkRule.PerEnum.fromValue(
                        rule.per().name().toLowerCase(Locale.ROOT)),
                rule.modes(),
                rule.order(),
                rule.models());
    }

    static org.fuin.porelo.planner.app.answers.RepositoryWarning repositoryWarning(
            final RepositoryWarning warning) {
        final org.fuin.porelo.planner.store.@Nullable Correction correction = warning.correction();
        return new org.fuin.porelo.planner.app.answers.RepositoryWarning(
                warning.repository(),
                warning.kind(),
                warning.missing(),
                warning.defaults(),
                warning.differing(),
                correction == null
                        ? null
                        : new org.fuin.porelo.planner.app.answers.Correction(
                                correction.kind(), correction.choices()));
    }
}
