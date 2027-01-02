package org.fuin.porelo.planner.app;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import org.fuin.porelo.contracts.planner.IssueAnswered;
import org.fuin.porelo.contracts.planner.IssueReported;
import org.fuin.porelo.contracts.planner.IssueWork;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReportedTasks;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.jspecify.annotations.Nullable;

/** What the runs of a project know of its issues, one answer per issue. */
final class IssueWorks {

    private IssueWorks() {}

    /**
     * The work of each issue that has any. Only the issues the runs name and the board's working
     * issues can have work, so the board is not walked for them.
     *
     * @param board the board
     * @param snapshot the runs
     * @param working the board's working issues, as {@link WorkingIssues} finds them
     * @return the issues' work by id, in the ids' order; an issue left out has none
     */
    static SortedMap<String, IssueWork> of(
            final Board board, final Snapshot snapshot, final Set<String> working) {
        final Map<String, List<Run>> naming = new HashMap<>();
        for (final Run run : snapshot.runs().values()) {
            for (final String issue : named(run)) {
                naming.computeIfAbsent(issue, none -> new java.util.ArrayList<>()).add(run);
            }
        }
        final Set<String> ids = new HashSet<>(naming.keySet());
        ids.addAll(working);
        final BiPredicate<String, Set<String>> held = WorkRun.held(snapshot);
        final SortedMap<String, IssueWork> works = new TreeMap<>();
        for (final String id : ids) {
            final IssueWork work =
                    of(board, snapshot, naming.getOrDefault(id, List.of()), held, id);
            if (!none(work)) {
                works.put(id, work);
            }
        }
        return works;
    }

    /**
     * The work of one issue, with nothing in it when it has none.
     *
     * @param board the board
     * @param snapshot the runs
     * @param issue the issue's id
     * @return its work
     */
    static IssueWork of(final Board board, final Snapshot snapshot, final String issue) {
        return of(board, snapshot, snapshot.runs().values(), WorkRun.held(snapshot), issue);
    }

    /** The issues a run can say anything of: those it reads, keeps a place of or has a task at. */
    private static Set<String> named(final Run run) {
        final Set<String> issues = new LinkedHashSet<>(run.issues().keySet());
        issues.addAll(run.places().keySet());
        for (final Offer offer : run.offers()) {
            issues.addAll(offer.binding().issues());
        }
        return issues;
    }

    private static IssueWork of(
            final Board board,
            final Snapshot snapshot,
            final Collection<Run> runs,
            final BiPredicate<String, Set<String>> held,
            final String issue) {
        // A person's issue needs no agent's choice, whatever a run recorded before the switch; one
        // a task works on all the same asks the person about that.
        final boolean manual =
                WorkAnswers.manual(board, issue)
                        && runs.stream().noneMatch(run -> WorkAnswers.started(run, issue));
        final NextStep.Progress progress = WorkAnswers.progress(board, runs, issue);
        // Work this planner did not start is only shown; it asks the person for nothing here.
        final boolean raised = !manual && progress != null && progress.needsYou();
        return new IssueWork(
                issue,
                progress == null ? null : (long) progress.rounds().rounds(),
                progress == null ? null : (long) progress.rounds().roundsMost(),
                runs.stream().anyMatch(run -> WorkAnswers.atWork(board, run, issue)),
                raised,
                !manual && progress != null && progress.rounds().stopped(),
                // A run that raised the issue is this planner's, whatever its offers say.
                !raised && lost(board, held, issue),
                raised && progress != null ? progress.reason() : "NONE",
                progress == null ? null : WorkAnswers.findings(progress.findings()),
                answered(snapshot, WorkAnswers.told(board, runs, issue), issue),
                raised ? reported(snapshot, runs, issue) : null);
    }

    /**
     * The deputy's last answer in the plan of the run the issue's work is told from, until the
     * issue asks anew; none for the person's own.
     */
    private static @Nullable IssueAnswered answered(
            final Snapshot snapshot, final @Nullable Run told, final String issue) {
        final @Nullable String plan = told == null ? null : told.plan();
        final @Nullable DeputyItem item =
                plan == null ? null : snapshot.deputy().get(DeputyItem.key(plan, issue));
        final DeputyItem.@Nullable Last last = item == null ? null : item.last();
        return plan == null || last == null || !last.stands() || last.role() == null
                ? null
                : new IssueAnswered(last.answer(), plan, last.at(), last.reason(), last.askedFor());
    }

    /** What the plan's deputy reported of the issue's task, while the issue asks for that. */
    private static @Nullable IssueReported reported(
            final Snapshot snapshot, final Collection<Run> runs, final String issue) {
        for (final Run run : runs) {
            final NextStep.@Nullable Progress progress = run.issues().get(issue);
            final @Nullable ReportedTask report =
                    progress == null ? null : ReportedTasks.asking(snapshot, run, issue, progress);
            if (report != null) {
                return new IssueReported(
                        report.finding().name(),
                        report.plan(),
                        report.measured(),
                        report.bound(),
                        report.rule(),
                        report.reason(),
                        report.stopped() ? "STOPPED" : "PERSON_ASKED");
            }
        }
        return null;
    }

    /**
     * Whether an issue stands in a working state with no run over it, so an issue moved beside an
     * ended run reads as elsewhere.
     */
    private static boolean lost(
            final Board board, final BiPredicate<String, Set<String>> held, final String id) {
        final BoardIndex index = BoardIndex.of(board);
        return index.issues(id).stream()
                .anyMatch(
                        issue ->
                                WorkingIssues.working(board, issue)
                                        && !held.test(id, index.storyIds(id, issue.parent())));
    }

    private static boolean none(final IssueWork work) {
        return work.rounds() == null
                && work.roundsMost() == null
                && !work.atWork()
                && !work.needsYou()
                && !work.readingStopped()
                && !work.noRunHere()
                && work.findings() == null;
    }
}
