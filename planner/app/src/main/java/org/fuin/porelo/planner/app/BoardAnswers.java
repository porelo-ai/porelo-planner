package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.planner.Phase;
import org.fuin.porelo.contracts.planner.RuleBreach;
import org.fuin.porelo.contracts.planner.State;
import org.fuin.porelo.contracts.planner.Tracker;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/** Maps a board with its workflow to the contract records without HTTP; it knows no run. */
final class BoardAnswers {

    private BoardAnswers() {}

    /** The longest message of a failed look the contract lets through. */
    private static final int MESSAGE = 1000;

    static Tracker tracker(final org.fuin.porelo.planner.store.Tracker tracker) {
        return new Tracker(
                switch (tracker.kind()) {
                    case ADAPTER -> Tracker.KindWords.ADAPTER;
                    case LOCAL -> Tracker.KindWords.LOCAL;
                },
                tracker.adapter(),
                tracker.displayName(),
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
            org.fuin.porelo.contracts.planner.@org.jspecify.annotations.Nullable LookFailure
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

        private static org.fuin.porelo.contracts.planner.LookFailure answer(
                final org.fuin.porelo.planner.store.LookFailure failure) {
            return new org.fuin.porelo.contracts.planner.LookFailure(
                    switch (failure.kind()) {
                        case RATE_LIMITED ->
                                org.fuin.porelo.contracts.planner.LookFailure.KindWords
                                        .RATE_LIMITED;
                        case UNREACHABLE ->
                                org.fuin.porelo.contracts.planner.LookFailure.KindWords.UNREACHABLE;
                        case REFUSED ->
                                org.fuin.porelo.contracts.planner.LookFailure.KindWords.REFUSED;
                    },
                    failure.message().length() > MESSAGE
                            ? failure.message().substring(0, MESSAGE)
                            : failure.message(),
                    failure.retryAt() == null ? null : failure.retryAt().toString());
        }
    }

    /** Maps the project's workflow, which knows nothing of its work rules. */
    static org.fuin.porelo.contracts.planner.Workflow workflowOf(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final Freshness freshness) {
        final Workflow workflow = board.workflow();
        return new org.fuin.porelo.contracts.planner.Workflow(
                board.revision().value(),
                freshness.confirmedAt() == null ? null : freshness.confirmedAt().toString(),
                freshness.lookFailure(),
                tracker(tracker),
                workflow.states().stream()
                        .map(
                                state ->
                                        new State(
                                                state,
                                                kind(workflow, state),
                                                workflow.measured().contains(state),
                                                workflow.boxes().get(state),
                                                state.equals(workflow.preAnalysis())
                                                        ? Boolean.TRUE
                                                        : null))
                        .toList(),
                workflow.phases().stream()
                        .map(phase -> new Phase(phase.name(), phase.states()))
                        .toList(),
                board.faults(),
                reasons);
    }

    /**
     * Maps a whole board with the minutes left of its issues.
     *
     * @param minutes the minutes left of the board's issues, by id
     * @param preAnalyses what became of the start of each story's pre-analysis, by story
     */
    static org.fuin.porelo.contracts.planner.Board boardOf(
            final Board board,
            final boolean reasons,
            final org.fuin.porelo.planner.store.Tracker tracker,
            final Freshness freshness,
            final List<org.fuin.porelo.contracts.planner.PendingSave> pendingSaves,
            final Map<String, Double> minutes,
            final Map<String, PreAnalysisStart> preAnalyses) {
        final Map<String, String> least = StoryRules.leastPriorities(board);
        return board(
                workflowOf(board, reasons, tracker, freshness),
                board,
                reasons,
                board.stories().stream()
                        .map(
                                story ->
                                        BoardViews.story(
                                                board,
                                                story,
                                                minutes,
                                                least.get(story.id()),
                                                preAnalyses.get(story.id())))
                        .toList(),
                board.unlisted().stream().map(BoardViews::unlistedIssue).toList(),
                StoryRules.of(board).stream().map(BoardAnswers::ruleBreach).toList(),
                pendingSaves,
                BoardViews.noStory(board, minutes, issue -> true));
    }

    /**
     * The board answer of a board's parts mapped: what the board itself carries beside its rows is
     * mapped here, the rows are given.
     */
    static org.fuin.porelo.contracts.planner.Board board(
            final org.fuin.porelo.contracts.planner.Workflow workflow,
            final Board board,
            final boolean reasons,
            final List<org.fuin.porelo.contracts.planner.Story> stories,
            final List<org.fuin.porelo.contracts.planner.UnlistedIssue> unlisted,
            final List<RuleBreach> rules,
            final List<org.fuin.porelo.contracts.planner.PendingSave> pendingSaves,
            final List<org.fuin.porelo.contracts.planner.Issue> noStory) {
        return new org.fuin.porelo.contracts.planner.Board(
                workflow.revision(),
                workflow.confirmedAt(),
                workflow.lookFailure(),
                workflow.tracker(),
                board.takes().priorities().stream()
                        .map(
                                word ->
                                        org.fuin.porelo.contracts.planner.Priority.valueOf(
                                                word.toUpperCase(java.util.Locale.ROOT)))
                        .toList(),
                AttachmentViews.limits(board),
                board.faults().contains(StoreException.VaultLocked.FAULT) ? Boolean.TRUE : null,
                board.names(),
                board.repositoryWarnings().stream().map(BoardAnswers::repositoryWarning).toList(),
                workflow.states(),
                workflow.phases(),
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
        return new RuleBreach(breach.item(), breach.rule().spelled(), breach.words());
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

    static org.fuin.porelo.contracts.planner.RepositoryWarning repositoryWarning(
            final RepositoryWarning warning) {
        final org.fuin.porelo.planner.store.@Nullable Correction correction = warning.correction();
        return new org.fuin.porelo.contracts.planner.RepositoryWarning(
                warning.repository(),
                warning.kind(),
                warning.missing(),
                warning.defaults(),
                warning.differing(),
                correction == null
                        ? null
                        : new org.fuin.porelo.contracts.planner.Correction(
                                correction.kind(), correction.choices()));
    }
}
