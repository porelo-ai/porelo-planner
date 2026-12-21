package org.fuin.porelo.planner.core.porelo;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkProposal;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRules;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * What the release of a stock has to name: each repository its work may start a task in, with the
 * tasks that wait for a key there, and whether a task that waits reads every repository. It names
 * the repositories of the offers that wait and of the open issues an agent works, those held back
 * included, so a repository stands there before its first task is offered. The tasks counted are
 * those the planner starts from the stock without a press, by the rule the starter follows, so they
 * add up to the keys the stock is to hold: a task that reads every repository and names none counts
 * in the project's own repository. Where a task's repository cannot be told, as with no board or no
 * own repository to count it in, what the release names is not known.
 *
 * @param wanted the tasks that wait for a key, by repository, in the order of the names
 * @param wholeProject whether a task that waits reads every repository of the project
 * @param known whether every task wanted could be counted in a repository
 */
public record ReleaseRepositories(
        Map<String, Integer> wanted, boolean wholeProject, boolean known) {

    /** Nothing to release. */
    public static final ReleaseRepositories NONE = new ReleaseRepositories(Map.of(), false, true);

    /** Not known, as without a board. */
    public static final ReleaseRepositories UNKNOWN =
            new ReleaseRepositories(Map.of(), false, false);

    /** Keeps the repositories in the order of their names. */
    public ReleaseRepositories {
        wanted = Collections.unmodifiableMap(new TreeMap<>(wanted));
    }

    /**
     * What a run's stock has to name: its offers that draw from it, what a plan's run holds back
     * until a blocker or a wait is done, and its story's open issues an agent works.
     *
     * @param run the run
     * @param board the board as it stands
     * @param work the project's work rules
     * @return what the release has to name
     */
    public static ReleaseRepositories of(final Run run, final Board board, final Work work) {
        final Builder release = new Builder(board);
        for (final Offer offer : run.offers()) {
            if (StartRule.drawsFromRun(run, offer, board, work)) {
                release.wants(ReleaseNeed.of(offer.arguments(), release.own));
            }
        }
        if (StartRule.heldFromPlan(run, board, work) > 0) {
            final WorkRule rule = WorkRules.check(board.workflow(), work).rules().get(run.to());
            if (rule != null) {
                // A rule that works by story names the one repository its task works in.
                final @Nullable String named =
                        rule.per() == WorkRule.Per.STORY ? rule.repository() : null;
                for (final String held : WorkRun.waitingToStart(run, board, work)) {
                    release.wants(
                            new ReleaseNeed(
                                    named != null
                                            ? named
                                            : board.issue(held).map(Issue::repository).orElse(null),
                                    rule.role().workspace() == Role.Workspace.ALL_REPOSITORIES));
                }
            }
        }
        release.open(run.ofNoStory() ? List.of(run.story()) : storyIssues(board, run.story()));
        return release.built();
    }

    /**
     * What the stock of a story's Start has to name before its order: the first task of each
     * repository's work an unattended order starts without a press, and the story's open issues an
     * agent works, those held back included.
     *
     * @param board the board the proposal was made on
     * @param story the story, or the issue of no story worked as one
     * @param proposal the proposal
     * @param role the role of the proposal's rule
     * @param mode the mode its first tasks take
     * @return what the release has to name
     */
    public static ReleaseRepositories of(
            final Board board,
            final String story,
            final WorkProposal proposal,
            final Role role,
            final String mode) {
        final Builder release = new Builder(board);
        final boolean drawn = StartRule.notOurs(role, mode, false) == null;
        for (final WorkProposal.Repository repository : proposal.repositories()) {
            final ReleaseNeed need =
                    new ReleaseNeed(
                            repository.repository(),
                            role.workspace() == Role.Workspace.ALL_REPOSITORIES);
            if (drawn) {
                release.wants(need);
            } else {
                release.names(need.repository());
            }
        }
        release.open(storyIssues(board, story));
        return release.built();
    }

    /**
     * What two stocks' releases have to name together, as one plan's runs share its stock.
     *
     * @param other the other
     * @return both, the tasks of a repository added
     */
    public ReleaseRepositories plus(final ReleaseRepositories other) {
        final Map<String, Integer> both = new TreeMap<>(wanted);
        other.wanted.forEach((repository, tasks) -> both.merge(repository, tasks, Integer::sum));
        return new ReleaseRepositories(
                both, wholeProject || other.wholeProject, known && other.known);
    }

    /**
     * The project's own repository, which a task that names none starts in.
     *
     * @param board the board
     * @return its first repository, or null where it names none
     */
    public static @Nullable String ownRepository(final Board board) {
        return board.names().isEmpty() ? null : board.names().getFirst();
    }

    private static List<String> storyIssues(final Board board, final String story) {
        return board.story(story).map(Story::issues).orElse(List.of());
    }

    /** Gathers the repositories and the tasks wanted in each. */
    static final class Builder {
        private final Board board;
        private final @Nullable String own;
        private final Map<String, Integer> wanted = new TreeMap<>();
        private boolean whole;
        private boolean known = true;

        Builder(final Board board) {
            this.board = board;
            this.own = ownRepository(board);
        }

        /** Counts one task: one that reads every repository and names none, in the own one. */
        void wants(final ReleaseNeed need) {
            whole |= need.wholeProject();
            final @Nullable String named = need.repository();
            final @Nullable String repository = named == null && need.wholeProject() ? own : named;
            if (repository == null) {
                known = false;
            } else {
                wanted.merge(repository, 1, Integer::sum);
            }
        }

        void names(final @Nullable String repository) {
            if (repository != null) {
                wanted.putIfAbsent(repository, 0);
            }
        }

        /** Names the repository of each issue that is open and an agent's. */
        void open(final List<String> issues) {
            for (final String id : issues) {
                board.issue(id)
                        .filter(issue -> issue.worker() != Worker.MANUAL)
                        .filter(issue -> !board.workflow().closed().contains(issue.state()))
                        .ifPresent(issue -> names(issue.repository()));
            }
        }

        ReleaseRepositories built() {
            return new ReleaseRepositories(wanted, whole, known);
        }
    }
}
