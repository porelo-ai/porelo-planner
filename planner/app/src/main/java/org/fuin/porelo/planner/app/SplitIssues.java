package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.contracts.planner.TrackerProblem;
import org.fuin.porelo.planner.core.NewIssues;
import org.fuin.porelo.planner.core.SplitSaves;
import org.fuin.porelo.planner.core.StoryState;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes the issues of a split in one project as {@code createIssue} makes one that names neither a
 * priority nor a worker nor labels, in the workflow's backlog state.
 */
final class SplitIssues implements SplitSaves {

    private static final Logger LOG = LoggerFactory.getLogger(SplitIssues.class);

    private final String project;

    private final BoardProjects projects;

    private final IssueCreation creation;

    private final CommandQueues queues;

    private final BoardService.ItemProblems problems;

    /**
     * Makes the issues of one project's splits.
     *
     * @param project the project's checked name
     * @param projects the projects the planner plans
     * @param creation makes an issue
     * @param queues gives the queue that knows the saves
     * @param problems answers a refused issue as the call alone would
     */
    SplitIssues(
            final String project,
            final BoardProjects projects,
            final IssueCreation creation,
            final CommandQueues queues,
            final BoardService.ItemProblems problems) {
        this.project = project;
        this.projects = projects;
        this.creation = creation;
        this.queues = queues;
        this.problems = problems;
    }

    @Override
    public Fate make(final String group, final NewIssue issue) {
        final AtomicReference<@Nullable String> made = new AtomicReference<>();
        try {
            final BoardProjects.Given given = projects.given(project);
            // No task would ever work it there, and it would count against the person's bound.
            NewIssues.startable(given.store().board(), issue.repository());
            return new Fate.Made(
                    creation.addIssue(
                                    project,
                                    given,
                                    request(issue, given.store()),
                                    false,
                                    Map.of(),
                                    group,
                                    made::set)
                            .id());
        } catch (final RuntimeException failed) {
            final @Nullable String stands = made.get();
            if (stands != null) {
                // It was made; what failed after it is the read of the board.
                warn("was made, and then failed", stands, failed);
                return new Fate.Made(stands);
            }
            return failed(group, failed);
        }
    }

    private static TrackerRequests.IssueRequest request(
            final NewIssue issue, final PlanningStore store) {
        final Board board = store.board();
        return new TrackerRequests.IssueRequest(
                issue.repository(),
                issue.title(),
                issue.mustBeTrue(),
                null,
                null,
                Basis.of(board),
                null,
                null,
                issue.story(),
                store.createsInState() ? backlog(board).orElse(null) : null,
                false,
                List.of(),
                issue.minutes());
    }

    private static Optional<String> backlog(final Board board) {
        return StoryState.of(board.workflow(), List.of()).map(StoryState::backlog);
    }

    /** What a failed save leaves: a refusal where surely nothing was written, else open. */
    private Fate failed(final String group, final RuntimeException failed) {
        if (held(group)) {
            return new Fate.Open(true);
        }
        if (failed instanceof StoreException refusal) {
            return refusal instanceof StoreException.Busy
                            || !StoreException.refusedBeforeWriting(refusal)
                    ? new Fate.Open(false)
                    : refused(
                            problems.failed(
                                    refusal, changed -> projects.changed(project, changed.ids())));
        }
        try {
            return refused(problems.refused(failed));
        } catch (final RuntimeException fault) {
            warn("was not made", group, fault);
            return new Fate.Open(false);
        }
    }

    private static Fate refused(final TrackerProblem problem) {
        return new Fate.Refused(problem.toJson());
    }

    /** Whether the queue still sends a save or holds it for the person. */
    private boolean held(final String group) {
        return queue().known(group) instanceof CommandQueue.Known.Waiting
                || projects.held(project).groups().stream()
                        .anyMatch(each -> each.id().equals(group));
    }

    private CommandQueue queue() {
        return queues.queue(project, projects.store(project));
    }

    @Override
    public Fate found(final String group, final NewIssue issue, final Set<String> others) {
        if (held(group)) {
            return new Fate.Open(true);
        }
        // Read anew: the board held after a start can be older than a save right before the stop.
        final Board board = projects.store(project).refresh();
        final Optional<String> stands = standing(board, issue, others);
        if (stands.isPresent()) {
            return new Fate.Made(stands.get());
        }
        if (projects.held(project) instanceof DirectSaves) {
            // Such a store writes on the call and holds nothing: what its board lacks was not made.
            return make(group, issue);
        }
        return refused(
                problems.refused(
                        NewIssues.refused(
                                "",
                                "Its save was dropped, so the issue was not made; split again if"
                                        + " it is still needed.")));
    }

    /**
     * The issue of the story that is the one asked for, by all that was asked of it, and made by no
     * other save.
     */
    private static Optional<String> standing(
            final Board board, final NewIssue asked, final Set<String> others) {
        final List<String> under = board.story(asked.story()).map(Story::issues).orElse(List.of());
        return under.stream()
                .filter(id -> !others.contains(id))
                .map(board::issue)
                .flatMap(Optional::stream)
                .filter(issue -> issue.repository().equals(asked.repository()))
                .filter(issue -> issue.title().equals(asked.title().strip()))
                .filter(issue -> Double.valueOf(asked.minutes()).equals(issue.estimate()))
                .map(Issue::id)
                .findFirst();
    }

    @Override
    public Fate placed(final String group, final String issue, final boolean first) {
        final PlanningStore store = projects.store(project);
        if (store.createsInState()) {
            return new Fate.Made(issue);
        }
        try {
            final Board held = store.board();
            final Board board = held.issue(issue).isPresent() ? held : store.lookUp(Set.of(issue));
            final @Nullable String state = board.issue(issue).map(Issue::state).orElse(null);
            final @Nullable String backlog = backlog(board).orElse(null);
            if (state == null) {
                // Made just now it may not show yet; later it was taken away.
                return first ? new Fate.Open(false) : left(issue);
            }
            if (backlog == null || !state.equals(board.workflow().states().getFirst())) {
                // It stands in the backlog, or somebody moved it on already.
                return new Fate.Made(issue);
            }
            if (state.equals(backlog)) {
                return new Fate.Made(issue);
            }
            if (!first && !(queue().known(group) instanceof CommandQueue.Known.NeverTaken)) {
                return held(group) ? new Fate.Open(true) : left(issue);
            }
            creation.place(project, store, board, issue, backlog, group);
            return new Fate.Made(issue);
        } catch (final RuntimeException failed) {
            final Fate fate = failed(group, failed);
            return fate instanceof Fate.Refused ? left(issue) : fate;
        }
    }

    /** An issue whose move was dropped or refused stays where the tracker made it. */
    private Fate left(final String issue) {
        LOG.warn(
                "The new issue {} of project {} was not moved into the backlog.",
                LogText.of(issue),
                LogText.of(project));
        return new Fate.Made(issue);
    }

    private void warn(final String what, final String of, final RuntimeException failed) {
        LOG.warn(
                "An issue of a split of project {} {}: {}: {}",
                LogText.of(project),
                what,
                LogText.of(of),
                LogText.of(String.valueOf(failed.getMessage())));
    }
}
