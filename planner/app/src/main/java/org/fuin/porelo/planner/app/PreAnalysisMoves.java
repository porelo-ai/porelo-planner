package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.BoardAssistants;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.PreAnalysis;
import org.fuin.porelo.planner.core.Rules;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The planner's own moves of a story into its pre-analysis and back, each written on the call, so
 * no assistant is started for a story that does not stand there.
 */
public final class PreAnalysisMoves {

    private static final Logger LOG = LoggerFactory.getLogger(PreAnalysisMoves.class);

    private final BoardService boards;

    PreAnalysisMoves(final BoardService boards) {
        this.boards = boards;
    }

    /**
     * Judges the story as {@link #enter} does, writing nothing.
     *
     * @param project the project's checked name
     * @param given the project's entry
     * @param story the story's id
     * @param seen the versions the person saw
     */
    void judge(
            final String project,
            final BoardProjects.Given given,
            final String story,
            final Basis seen) {
        final PlanningStore store = given.store();
        PreAnalysis.enter(
                store.board(), story, SaveNames.seen(boards.queue(project, store), store, seen));
    }

    /**
     * Claims the story for the offer in the work record and then moves it into the pre-analysis, as
     * one save in the order of the saves of this story. Only a move surely not written takes the
     * claim back; one that waits, or whose end nobody knows, keeps it and is thrown as what it is.
     *
     * @param project the project's checked name
     * @param given the project's entry
     * @param work the project's work, whose record holds the claim
     * @param offer the offer the story is claimed for
     * @param story the story's id
     * @param seen the versions the person saw
     * @return the state it stood in, once the move is confirmed
     * @throws Moves.Refused as {@link PreAnalysis#enter} refuses it, or {@code MoveNotAllowed}
     *     while an earlier start's move of the story is not settled
     * @throws WorkRefusal {@code MoveNotAllowed} when the store cannot write the state
     */
    String enter(
            final String project,
            final BoardProjects.Given given,
            final WorkRun work,
            final String offer,
            final String story,
            final Basis seen) {
        return inTurn(
                given,
                story,
                () -> {
                    final PlanningStore store = given.store();
                    final Board board = store.board();
                    final Basis judged = SaveNames.seen(boards.queue(project, store), store, seen);
                    final Moves.Planned planned = PreAnalysis.enter(board, story, judged);
                    final String from = board.story(story).map(Story::state).orElseThrow();
                    claim(project, boards.queue(project, store), board, work, offer, story);
                    try {
                        write(
                                project,
                                store,
                                board,
                                planned,
                                judged,
                                PreAnalysis.recheck(story),
                                offer);
                    } catch (final Unwritten refused) {
                        work.forgetPreAnalysis(offer);
                        throw refused.why;
                    }
                    LOG.info(
                            "Moved story {} of project {} into its pre-analysis",
                            LogText.of(story),
                            LogText.of(project));
                    return from;
                });
    }

    /** Notes the story as the offer's before anything of its move is sent. */
    private static void claim(
            final String project,
            final CommandQueue queue,
            final Board board,
            final WorkRun work,
            final String offer,
            final String story) {
        final Set<String> settled =
                work.snapshot().boardAssistants().entrySet().stream()
                        .filter(each -> story.equals(each.getValue().story()))
                        .map(java.util.Map.Entry::getKey)
                        // Each offer's move is saved under the offer itself.
                        .filter(queue::ends)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
        final boolean claimed;
        try {
            claimed = work.claimPreAnalysis(offer, story, settled);
        } catch (final UnsupportedOperationException unavailable) {
            throw WorkRefusal.notOffered(project, "This store does not save work.");
        }
        if (!claimed) {
            throw PreAnalysis.claimed(board, story);
        }
    }

    /**
     * Whether the move of an offer's story into the pre-analysis waits and may still be written.
     *
     * @param project the project's checked name
     * @param given the project's entry
     * @param offer the offer
     * @return whether it waits
     */
    boolean entering(final String project, final BoardProjects.Given given, final String offer) {
        return boards.queue(project, given.store()).known(offer)
                instanceof CommandQueue.Known.Waiting;
    }

    /** The id of the one save that moves an offer's story back, the same at each try. */
    private static String back(final String offer) {
        return java.util
                .UUID
                .nameUUIDFromBytes(
                        (offer + " back").getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
    }

    /** Refuses a second move back beside an earlier one that may still be written or stand. */
    private static void settled(final CommandQueue queue, final String id) {
        final CommandQueue.Known known = queue.known(id);
        if (known instanceof CommandQueue.Known.Waiting
                || known instanceof CommandQueue.Known.Untold && !queue.ends(id)) {
            throw new IllegalStateException("Whether its move back stands is not known yet.");
        }
    }

    /**
     * Moves the story back to the state it came from, while it still stands in the pre-analysis
     * without an issue and the record names this offer as its newest; the record then lets go of
     * the story. A failure is not thrown, since its caller answers why no assistant works there.
     *
     * @param project the project's checked name
     * @param given the project's entry
     * @param work the project's work
     * @param offer the offer whose start was refused
     * @param story the story's id
     * @param to the state it came from
     * @return why the story may still stand there, or null when it does not for this offer
     */
    @Nullable String leave(
            final String project,
            final BoardProjects.Given given,
            final WorkRun work,
            final String offer,
            final String story,
            final String to) {
        try {
            inTurn(
                    given,
                    story,
                    () -> {
                        final PlanningStore store = given.store();
                        final Board board = store.board();
                        final boolean own =
                                offer.equals(
                                        BoardAssistants.ofStories(work.snapshot().boardAssistants())
                                                .get(story));
                        if (own
                                && board.story(story)
                                        .filter(each -> PreAnalysis.under(board, each))
                                        .isPresent()) {
                            settled(boards.queue(project, store), back(offer));
                            final List<Moves.Move> back = List.of(new Moves.Move(true, story, to));
                            write(
                                    project,
                                    store,
                                    board,
                                    Moves.check(board, back),
                                    Basis.of(board),
                                    new Recheck(
                                            Set.of(Recheck.Need.STORY_ISSUES, Recheck.Need.PARENT),
                                            Set.of(story),
                                            dependencies -> Rules.moves(dependencies, back)),
                                    back(offer));
                        }
                        work.endPreAnalysis(offer);
                        return to;
                    });
            return null;
        } catch (final RuntimeException stays) {
            final Throwable why = stays instanceof Unwritten unwritten ? unwritten.why : stays;
            LOG.warn(
                    "Story {} of project {} stays in its pre-analysis without an assistant: {}",
                    LogText.of(story),
                    LogText.of(project),
                    LogText.of(String.valueOf(why.getMessage())));
            return String.valueOf(why.getMessage());
        }
    }

    /**
     * Tells the project's windows the board after the moves.
     *
     * @param project the project's checked name
     * @param given the project's entry
     */
    void told(final String project, final BoardProjects.Given given) {
        boards.saved(project, given);
    }

    private static String inTurn(
            final BoardProjects.Given given,
            final String story,
            final java.util.function.Supplier<String> move) {
        return given.saves()
                .inTurn(
                        board -> SaveNames.items(board, Set.of(story)),
                        turn -> turn.free(move::get));
    }

    /** A move surely not written, with the refusal to tell. */
    private static final class Unwritten extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final transient RuntimeException why;

        Unwritten(final RuntimeException why) {
            super(why);
            this.why = why;
        }
    }

    /**
     * Writes a move and returns once it is confirmed.
     *
     * @throws Unwritten when surely nothing of it is written or sent later; any other failure
     *     leaves open whether the move stands
     */
    private void write(
            final String project,
            final PlanningStore store,
            final Board board,
            final Moves.Planned planned,
            final Basis seen,
            final Recheck recheck,
            final String id) {
        final CommandQueue queue = boards.queue(project, store);
        final CommandGroup group =
                CommandGroups.of(id, planned.writes().landed(board), seen, recheck, board);
        final CommandOutcome outcome;
        try {
            outcome = queue.submit(group);
        } catch (final RuntimeException thrown) {
            throw StoreException.refusedBeforeWriting(thrown) ? new Unwritten(thrown) : thrown;
        }
        final boolean unwritten =
                outcome instanceof CommandOutcome.Refused refused && !refused.mayHaveWritten();
        if (unwritten) {
            // Never sent later by itself: the story would stand there with no assistant.
            queue.letGo(group.id());
        }
        try {
            CommandGroups.done(outcome, store);
        } catch (final StoreException.NotSavable e) {
            final RuntimeException told =
                    MoveService.unsavable(
                            board, e, planned.writes().stories().values().iterator().next());
            throw unwritten ? new Unwritten(told) : told;
        } catch (final RuntimeException e) {
            throw unwritten ? new Unwritten(e) : e;
        }
    }
}
