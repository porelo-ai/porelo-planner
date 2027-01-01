package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.fuin.porelo.planner.core.BoardAssistants;
import org.fuin.porelo.planner.core.PreAnalysis;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.porelo.StartResult;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.BoardStart;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Moves each story back whose pre-analysis has no assistant any more: its task ended or is gone, or
 * its start was refused or lost with a planner that stopped. Only a story that still stands there
 * with no issue left, and only for the newest start the work record names for it. Each project is
 * looked at on a thread of its own, at each change of its tasks, its starts and its board.
 */
final class PreAnalysisSettling implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PreAnalysisSettling.class);

    /** How long a refused start stands on the board before its story is moved back. */
    static final Duration SAID = Duration.ofSeconds(5);

    /** Whether a recorded start may still work on its story. */
    enum Owns {
        /** The start is for no story, or its story stands in the pre-analysis and it is newest. */
        YES,
        /** The story left the pre-analysis or is gone, or a newer start works on it. */
        NO,
        /** The board cannot say now. */
        UNREAD
    }

    private final WorkProjects projects;

    private final WorkService work;

    private final PreAnalysisMoves moves;

    private final TaskLookup lookup;

    private final Consumer<String> tell;

    private final Clock clock;

    private final Duration said;

    private final Duration gone;

    /** When each start seen to be over has its story moved back, by project and offer. */
    private final Map<String, Map<String, Instant>> due =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final Set<String> running = new HashSet<>();

    private final Set<String> again = new HashSet<>();

    private boolean closed;

    /**
     * Makes the settling.
     *
     * @param projects the projects the planner plans
     * @param work tells what became of a start
     * @param moves moves a story back
     * @param lookup finds a start's task by its key
     * @param tell tells a project's windows its board as it stands
     * @param clock the clock
     * @param said how long a refused start stands on the board before its story is moved back
     * @param gone how long a start without a task is looked for, since Porelo may still be making
     *     it for a planner that stopped; a move back that failed is tried again after it too
     */
    PreAnalysisSettling(
            final WorkProjects projects,
            final WorkService work,
            final PreAnalysisMoves moves,
            final TaskLookup lookup,
            final Consumer<String> tell,
            final Clock clock,
            final Duration said,
            final Duration gone) {
        this.projects = projects;
        this.work = work;
        this.moves = moves;
        this.lookup = lookup;
        this.tell = tell;
        this.clock = clock;
        this.said = said;
        this.gone = gone;
    }

    /**
     * Judges whether a recorded start may still work on its story.
     *
     * @param snapshot the work record
     * @param board the board
     * @param offer the start's offer
     * @return whether it may
     */
    static Owns owns(final Snapshot snapshot, final Board board, final String offer) {
        final @Nullable BoardStart start = snapshot.boardAssistants().get(offer);
        final @Nullable String story = start == null ? null : start.story();
        if (story == null) {
            return Owns.YES;
        }
        if (!offer.equals(BoardAssistants.ofStories(snapshot.boardAssistants()).get(story))) {
            return Owns.NO;
        }
        if (board.story(story).filter(each -> PreAnalysis.under(board, each)).isPresent()) {
            return Owns.YES;
        }
        return board.story(story).isEmpty()
                        && board.faults().contains(StoreException.VaultLocked.FAULT)
                ? Owns.UNREAD
                : Owns.NO;
    }

    /**
     * Takes a change of a project's tasks, starts or board; it waits for nothing.
     *
     * @param project the project's name
     */
    void changed(final String project) {
        synchronized (this) {
            if (closed) {
                return;
            }
            again.add(project);
            if (!running.add(project)) {
                notifyAll();
                return;
            }
        }
        Thread.ofVirtual().name("pre-analysis-settling").start(() -> passes(project));
    }

    private void passes(final String project) {
        try {
            while (true) {
                synchronized (this) {
                    again.remove(project);
                }
                @Nullable Duration wait;
                try {
                    wait = pass(project);
                } catch (final RuntimeException failed) {
                    LOG.warn(
                            "The pre-analyses of project {} were not looked at: {}",
                            LogText.of(project),
                            LogText.of(String.valueOf(failed.getMessage())));
                    wait = gone;
                }
                synchronized (this) {
                    final long until =
                            System.nanoTime()
                                    + (wait == null ? 0 : Math.max(1_000_000, wait.toNanos()));
                    while (!closed && !again.contains(project)) {
                        final long left = (until - System.nanoTime()) / 1_000_000;
                        if (left <= 0) {
                            break;
                        }
                        wait(left);
                    }
                    if (closed || wait == null && !again.contains(project)) {
                        // In the same step as the check, so no change is lost between the two.
                        running.remove(project);
                        return;
                    }
                }
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
            synchronized (this) {
                running.remove(project);
            }
        }
    }

    /**
     * Looks once at the pre-analyses of a project.
     *
     * @param project the project's name
     * @return how long to wait before the next look where nothing changes, or null where only a
     *     change can tell more
     */
    @Nullable Duration pass(final String project) {
        if (!projects.known(project)) {
            due.remove(project);
            return null;
        }
        final Map<String, String> offers;
        try {
            offers =
                    BoardAssistants.ofStories(
                            projects.openWork(project).snapshot().boardAssistants());
        } catch (final WorkRefusal unread) {
            // Told again once the project's work is open.
            return null;
        }
        if (offers.isEmpty()) {
            return null;
        }
        final WorkProjects.Given given = projects.given(project);
        final Board board = given.store().board();
        final Map<String, Instant> ends = due.computeIfAbsent(project, name -> new HashMap<>());
        final Set<String> over = new HashSet<>();
        @Nullable Duration wait = null;
        boolean moved = false;
        for (final Map.Entry<String, String> each : offers.entrySet()) {
            final String story = each.getKey();
            final String offer = each.getValue();
            if (moves.entering(project, given.board(), offer)) {
                // Its move there waits and may yet be written, with no assistant to follow.
                wait = sooner(wait, gone);
                continue;
            }
            if (board.story(story).filter(at -> PreAnalysis.under(board, at)).isEmpty()) {
                continue;
            }
            final End end = end(project, offer);
            if (end == End.NONE) {
                continue;
            }
            if (end == End.MAKING) {
                // Whatever was waited for before counts no more: the time begins once it is over.
                wait = sooner(wait, gone);
                continue;
            }
            if (end == End.UNKNOWN) {
                // What was seen before still counts, so a refusal is told once.
                over.add(offer);
                wait = sooner(wait, gone);
                continue;
            }
            over.add(offer);
            final Instant now = clock.instant();
            @Nullable Instant at = ends.get(offer);
            if (at == null) {
                at = now.plus(end == End.ENDED ? Duration.ZERO : end == End.REFUSED ? said : gone);
                ends.put(offer, at);
                if (end == End.REFUSED) {
                    // Before the story leaves, so the windows can say why.
                    tell.accept(project);
                }
            }
            if (now.isBefore(at)) {
                wait = sooner(wait, Duration.between(now, at));
                continue;
            }
            if (moves.leave(
                            project,
                            given.board(),
                            given.work(),
                            offer,
                            story,
                            board.workflow().states().getFirst())
                    == null) {
                over.remove(offer);
                moved = true;
                LOG.info(
                        "Moved story {} of project {} out of its pre-analysis, which has no"
                                + " assistant any more",
                        LogText.of(story),
                        LogText.of(project));
            } else {
                ends.put(offer, now.plus(gone));
                wait = sooner(wait, gone);
            }
        }
        // One that runs after all, or whose story left, begins anew when it is seen over again.
        ends.keySet().retainAll(over);
        if (moved) {
            moves.told(project, given.board());
        }
        return wait;
    }

    private static Duration sooner(final @Nullable Duration one, final Duration other) {
        return one == null || other.compareTo(one) < 0 ? other : one;
    }

    /** How the assistant of a start stands. */
    private enum End {
        /** It works or may still come. */
        NONE,
        /** Porelo makes its task, which an image build may keep up for long. */
        MAKING,
        /** Nothing says it now. */
        UNKNOWN,
        /** Its task ended. */
        ENDED,
        /** This planner was told that it does not start. */
        REFUSED,
        /** No task stands for it and nobody starts one. */
        GONE
    }

    private End end(final String project, final String offer) {
        if (work.entering(offer)) {
            return End.UNKNOWN;
        }
        return switch (lookup.byCallerKey(project, offer)) {
            case TaskLookup.Found.NotReadable unread -> End.UNKNOWN;
            case TaskLookup.Found.Task task ->
                    switch (task.state()) {
                        case STARTING -> End.MAKING;
                        case RUNNING -> End.NONE;
                        case ENDED -> End.ENDED;
                    };
            case TaskLookup.Found.NotFound none ->
                    switch (work.assistantStart(project, offer)) {
                        case StartResult.Waiting waits -> End.NONE;
                        case StartResult.Starting starts -> End.UNKNOWN;
                        case StartResult.Started started -> End.GONE;
                        case StartResult.Refused refused ->
                                work.assistantRefused(project, offer) ? End.REFUSED : End.GONE;
                    };
        };
    }

    @Override
    public synchronized void close() {
        closed = true;
        notifyAll();
    }
}
