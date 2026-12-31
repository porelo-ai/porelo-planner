package org.fuin.porelo.planner.app;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.fuin.porelo.contracts.planner.NeedVersions;
import org.fuin.porelo.contracts.planner.PlanRunningWork;
import org.fuin.porelo.contracts.planner.PlanWorkNeed;
import org.fuin.porelo.contracts.planner.ProjectWorkNeed;
import org.fuin.porelo.contracts.planner.ProjectWorkReply;
import org.fuin.porelo.planner.core.DeputyAnswer;
import org.fuin.porelo.planner.core.DeputyAnswers;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlacedOffers;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/** Answers one plan's running work, with what its deputy may answer to each item now. */
final class PlanWorkService {

    private final WorkProjects projects;

    private final PlanCallers callers;

    private final TaskHelds helds;

    private final Function<String, PlacedOffers.@Nullable Decision> placed;

    /**
     * Answers over the projects.
     *
     * @param projects the projects the planner plans
     * @param callers reads who calls
     * @param helds the held items of the tasks
     * @param placed what a project's plans decided at the last pass, null before the first
     */
    PlanWorkService(
            final WorkProjects projects,
            final PlanCallers callers,
            final TaskHelds helds,
            final Function<String, PlacedOffers.@Nullable Decision> placed) {
        this.projects = projects;
        this.callers = callers;
        this.helds = helds;
        this.placed = placed;
    }

    /**
     * Reads the work of a plan.
     *
     * @param project the project's checked name
     * @param plan the plan's checked id
     * @param caller who calls: the person, or a task of the plan whose role may decide
     * @return the plan's runs and the items that ask, none of either for an ended plan
     * @throws WorkRefusal when the call is refused, or the plan is a draft or none of the project
     * @throws org.fuin.porelo.planner.store.StoreException when the project's board cannot be read
     */
    PlanRunningWork work(final String project, final String plan, final Caller caller) {
        final PlanCallers.Read read = callers.read(project, caller);
        final PlacedOffers.@Nullable Decision now = placed.apply(project);
        final WorkRun work = projects.work(project);
        final DeputyAnswers.Open open =
                ScopedValue.where(PlanningStore.BOARD_WAIT, PlanningStore.BoardWait.READ)
                        .call(
                                () ->
                                        work.deputy()
                                                .open(
                                                        project,
                                                        plan,
                                                        kept ->
                                                                read.judge(
                                                                        kept,
                                                                        plan,
                                                                        Role.Right.DECIDE),
                                                        NeedsYouAnswers.hold(now, plan)));
        final Board board = open.board();
        if (board == null) {
            return new PlanRunningWork(open.revision(), List.of(), List.of());
        }
        final Snapshot planned = of(plan, open.work());
        final ProjectWorkReply reply =
                ProjectWorks.of(
                        board,
                        work.rules().current(),
                        planned,
                        helds.in(project),
                        Set.of(),
                        KeyStocks.unavailable(),
                        project,
                        now,
                        null,
                        null,
                        null);
        return new PlanRunningWork(
                open.revision(),
                reply.runs(),
                // Asked of the runs, since the project's work tells what waits for a key by its
                // plan and not by its issue.
                planned.runs().values().stream()
                        .flatMap(
                                run ->
                                        ProjectWorks.needs(board, run, false).stream()
                                                // An issue the board lost has no version to
                                                // answer on.
                                                .filter(
                                                        need ->
                                                                open.needs()
                                                                        .containsKey(need.issue()))
                                                .map(need -> told(need, run, open.needs())))
                        .sorted(
                                Comparator.comparing(PlanWorkNeed::story)
                                        .thenComparing(PlanWorkNeed::issue))
                        .toList());
    }

    private static PlanWorkNeed told(
            final ProjectWorkNeed need,
            final Run run,
            final Map<String, DeputyAnswers.Need> needs) {
        // A need of a run names an issue; only an analysis's need, which no run asks, does not.
        final String issue = Objects.requireNonNull(need.issue());
        final DeputyAnswers.Need asked = Objects.requireNonNull(needs.get(issue));
        return new PlanWorkNeed(
                issue,
                Objects.requireNonNull(need.story()),
                Objects.requireNonNull(need.reason()),
                need.since(),
                new NeedVersions(asked.issueVersion(), asked.itemMark()),
                asked.answers().stream().map(DeputyAnswer::name).toList(),
                WorkAnswers.startRefusal(
                        run, issue, Objects.requireNonNull(run.issues().get(issue))));
    }

    /** The record with the runs of one plan alone. */
    private static Snapshot of(final String plan, final Snapshot work) {
        return work.withRuns(
                work.generation(),
                work.runs().entrySet().stream()
                        .filter(run -> plan.equals(run.getValue().plan()))
                        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
    }
}
