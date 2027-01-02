package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.fuin.porelo.planner.core.plan.UsageBoundSet;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** What the plans of a project used, from one read of Porelo's task records for all of them. */
final class PlanUsages {

    private static final Logger LOG = LoggerFactory.getLogger(PlanUsages.class);

    private PlanUsages() {}

    /**
     * What each running plan of a project used against its own bounds.
     *
     * @param project the project
     * @param work the project's work
     * @param running the project's running plans
     * @param records Porelo's task records
     * @return the usage of each plan that has a run, a deputy or an assistant, every sum unknown
     *     where Porelo does not answer
     */
    static List<PlanUsage> of(
            final String project,
            final WorkRun work,
            final List<Plan> running,
            final PlanListService.Records records) {
        // The runs first: a task they name has its record when the records are read after.
        final Snapshot snapshot = work.snapshot();
        final Map<String, Run> runs = snapshot.runs();
        final List<Plan> judged =
                running.stream()
                        .filter(
                                plan ->
                                        snapshot.deputies().containsKey(plan.id())
                                                || snapshot.assistants().containsKey(plan.id())
                                                || runs.values().stream()
                                                        .anyMatch(
                                                                run ->
                                                                        plan.id()
                                                                                .equals(
                                                                                        run
                                                                                                .plan())))
                        .toList();
        // Then each plan's log, also before the records: a task started meanwhile has none yet.
        final Map<String, java.util.Set<String>> started = new HashMap<>();
        final Map<String, UsageBoundSet> bounds = new HashMap<>();
        for (final Plan plan : judged) {
            try {
                final @Nullable Plans plans = work.plans(plan.id());
                final java.util.@Nullable Set<String> its =
                        plans == null ? java.util.Set.of() : plans.startedOffers();
                if (its != null) {
                    started.put(plan.id(), its);
                }
                final @Nullable UsageBoundSet set = plans == null ? null : plans.usageBoundSet();
                if (set != null) {
                    bounds.put(plan.id(), set);
                }
            } catch (final RuntimeException failed) {
                // Without the log a replaced run's tasks are not known: never a smaller sum.
                LOG.warn(
                        "The tokens of the plan {} of {} are not known: {}",
                        LogText.of(plan.id()),
                        LogText.of(project),
                        LogText.of(String.valueOf(failed.getMessage())));
            }
        }
        final @Nullable List<TaskRecord> read = since(project, judged, records);
        final List<PlanUsage> usages = new ArrayList<>();
        for (final Plan plan : judged) {
            final @Nullable PlanUsage usage =
                    read == null
                            ? PlanUsage.unknown(plan)
                            : PlanUsage.of(
                                    plan,
                                    runs,
                                    started.get(plan.id()),
                                    UsageBoundSet.counted(bounds.get(plan.id()), read));
            if (usage != null) {
                usages.add(usage);
            }
        }
        return usages;
    }

    /**
     * The task records of the project since the first of the plans that is not a draft started.
     *
     * @param project the project
     * @param plans the plans
     * @param records Porelo's task records
     * @return the records, none without such a plan; null when Porelo does not answer, so that no
     *     plan's tokens read as fewer than they were
     */
    static @Nullable List<TaskRecord> since(
            final String project, final List<Plan> plans, final PlanListService.Records records) {
        final Optional<Instant> first =
                plans.stream()
                        .filter(plan -> plan.state() != PlanState.DRAFT)
                        .map(Plan::started)
                        .min(Comparator.naturalOrder());
        if (first.isEmpty()) {
            return List.of();
        }
        try {
            // A task of a plan starts after its plan; the minute covers a clock read twice.
            return records.since(project, first.get().minus(Duration.ofMinutes(1)));
        } catch (final TaskRecords.Unanswered unanswered) {
            LOG.info(
                    "The tokens of the plans of {} are not known: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(unanswered.getMessage())));
            return null;
        }
    }
}
