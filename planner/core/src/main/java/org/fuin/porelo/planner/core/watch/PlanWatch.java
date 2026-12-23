package org.fuin.porelo.planner.core.watch;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.DeputyRules;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WatchRules;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.RefusedStarts;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * What the watch of one plan sees now.
 *
 * @param at when it was computed
 * @param tasks the plan's tasks at work, its deputy left out
 * @param findings what the person or the plan's deputy should look at
 */
public record PlanWatch(Instant at, List<Task> tasks, List<Finding> findings) {

    /** Keeps the lists. */
    public PlanWatch {
        tasks = List.copyOf(tasks);
        findings = List.copyOf(findings);
    }

    /**
     * One task of the plan at work.
     *
     * @param task the task's name
     * @param issues the issues it works on
     * @param lastSign the last sign of its work the planner knows
     * @param noEstimate whether its silence is not judged, as an issue of it has no estimate
     * @param mark the task's state as a caller sends it back; a new start, report or refusal gives
     *     a new one
     */
    public record Task(
            String task, List<String> issues, Instant lastSign, boolean noEstimate, String mark) {

        /** Keeps the issues. */
        public Task {
            issues = List.copyOf(issues);
        }
    }

    /** What a finding is about. */
    public enum Kind {
        /** No sign of work for longer than the estimate times the factor. */
        STALLED,
        /** The reading rounds are used up and the issue waits. */
        ROUNDS_EXCEEDED,
        /** A start was refused again after the retries the work rules give. */
        STARTS_REFUSED
    }

    /**
     * One finding.
     *
     * @param finding what it is
     * @param issue the issue
     * @param task the task at work, or null where none is and for refused starts
     * @param measured the minutes without a sign, the rounds or the refused starts
     * @param bound the bound it passed or reached, in the same unit
     */
    public record Finding(
            Kind finding, String issue, @Nullable String task, long measured, long bound) {}

    /**
     * Computes the watch of a running plan.
     *
     * @param plan the plan's id
     * @param work the work record
     * @param estimates the minutes each issue is expected to take, those estimated alone
     * @param watch the watch's rules
     * @param deputy the deputy's rules, whose retries bound the refused starts
     * @param signs reads the last sign of a task
     * @param now the time
     * @return the watch
     */
    public static PlanWatch of(
            final String plan,
            final Snapshot work,
            final Map<String, Double> estimates,
            final WatchRules watch,
            final DeputyRules deputy,
            final LastSigns signs,
            final Instant now) {
        final List<Task> tasks = new ArrayList<>();
        final List<Finding> findings = new ArrayList<>();
        for (final Run run : work.runs().values()) {
            if (!plan.equals(run.plan())) {
                continue;
            }
            final Map<String, String> atWork = new HashMap<>();
            for (final Offer offer : run.offers()) {
                final String task = offer.task();
                if (task == null || !works(offer)) {
                    continue;
                }
                offer.binding().issues().forEach(issue -> atWork.put(issue, task));
                final LastSigns.Sign sign = signs.of(work, offer);
                final Task seen = task(plan, work, offer, task, estimates, sign, now);
                tasks.add(seen);
                if (sign.told() && !seen.noEstimate()) {
                    stalled(findings, seen, estimates, watch, now);
                }
            }
            run.issues()
                    .forEach(
                            (issue, progress) -> {
                                final ReadingCycle.Rounds rounds = progress.rounds();
                                if (rounds.stopped() && rounds.rounds() >= rounds.roundsMost()) {
                                    findings.add(
                                            new Finding(
                                                    Kind.ROUNDS_EXCEEDED,
                                                    issue,
                                                    atWork.get(issue),
                                                    rounds.rounds(),
                                                    rounds.roundsMost()));
                                }
                                final int refused = refused(plan, work, issue);
                                if (refused > deputy.retries()) {
                                    findings.add(
                                            new Finding(
                                                    Kind.STARTS_REFUSED,
                                                    issue,
                                                    null,
                                                    refused,
                                                    deputy.retries() + 1L));
                                }
                            });
        }
        return new PlanWatch(now, tasks, findings);
    }

    /** Whether an offer's task is at work and is not the plan's deputy. */
    private static boolean works(final Offer offer) {
        return offer.status().equals("STARTED")
                && offer.ended() == null
                && !offer.binding().role().holds(Role.Right.DECIDE);
    }

    private static Task task(
            final String plan,
            final Snapshot work,
            final Offer offer,
            final String task,
            final Map<String, Double> estimates,
            final LastSigns.Sign sign,
            final Instant now) {
        final List<String> issues = offer.binding().issues();
        final int refused = issues.stream().mapToInt(issue -> refused(plan, work, issue)).sum();
        return new Task(
                task,
                issues,
                sign.at().isAfter(now) ? now : sign.at(),
                issues.isEmpty() || !estimates.keySet().containsAll(issues),
                offer.id() + "." + sign.reports() + "." + refused);
    }

    /** Adds a finding for each issue of a task that was silent past its bound. */
    private static void stalled(
            final List<Finding> findings,
            final Task task,
            final Map<String, Double> estimates,
            final WatchRules watch,
            final Instant now) {
        final double minutes =
                task.issues().stream()
                        .mapToDouble(issue -> estimates.getOrDefault(issue, 0.0))
                        .sum();
        final long bound = Math.max(1, (long) Math.ceil(minutes * watch.factor()));
        final long silent = Duration.between(task.lastSign(), now).toMinutes();
        if (silent > bound) {
            task.issues()
                    .forEach(
                            issue ->
                                    findings.add(
                                            new Finding(
                                                    Kind.STALLED,
                                                    issue,
                                                    task.task(),
                                                    silent,
                                                    bound)));
        }
    }

    /** How often an issue's starts were refused in the plan since one succeeded. */
    private static int refused(final String plan, final Snapshot work, final String issue) {
        final RefusedStarts refused = work.refusedStarts().get(issue);
        return refused != null && refused.plan().equals(plan) ? refused.count() : 0;
    }
}
