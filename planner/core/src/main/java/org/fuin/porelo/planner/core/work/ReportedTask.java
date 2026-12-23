package org.fuin.porelo.planner.core.work;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What a plan's deputy reported of one task of its plan, and what became of the report. It stands
 * in the work record, so it outlives a restart and the events of the plan's log.
 *
 * @param plan the plan's id
 * @param task the task's name
 * @param issues the issues the task works on
 * @param role the deputy's role
 * @param by the deputy's own offer
 * @param mark the task's state as the deputy saw it
 * @param finding what was found
 * @param measured what the watch measured, or null where it measures nothing
 * @param bound the bound that was passed, in the same unit, or null with {@code measured}
 * @param rule the broken rule's name, or null for any other finding
 * @param reason the deputy's words, one line
 * @param at when it was reported
 * @param stage how far it went
 * @param revision the plan's revision that first told of it, 0 until one did
 */
public record ReportedTask(
        String plan,
        String task,
        List<String> issues,
        String role,
        String by,
        String mark,
        Finding finding,
        @Nullable Long measured,
        @Nullable Long bound,
        @Nullable String rule,
        String reason,
        Instant at,
        Stage stage,
        long revision) {

    /** What a deputy may report of a task. */
    public enum Finding {
        /** No sign of work for longer than allowed. */
        STALLED,
        /** The reading rounds are used up. */
        ROUNDS_EXCEEDED,
        /** The task broke a rule of the project. */
        RULE_BROKEN
    }

    /** How far a report went. */
    public enum Stage {
        /** Porelo is asked to stop the task and has not said what became of it. */
        STOPPING,
        /** The task was stopped on this report. */
        STOPPED,
        /** Porelo would not stop the task, as it holds work, so it works on. */
        HELD,
        /** The plan's stops of the hour were used up, so the task works on. */
        PERSON_ASKED
    }

    /** Keeps the issues, and refuses a report that is not whole. */
    // Declared in full, since a compact constructor's parameters carry no nullness that the
    // app's NullAway reads from the compiled class.
    public ReportedTask(
            final String plan,
            final String task,
            final List<String> issues,
            final String role,
            final String by,
            final String mark,
            final Finding finding,
            final @Nullable Long measured,
            final @Nullable Long bound,
            final @Nullable String rule,
            final String reason,
            final Instant at,
            final Stage stage,
            final long revision) {
        this.plan = plan;
        this.task = task;
        this.issues = List.copyOf(issues);
        this.role = role;
        this.by = by;
        this.mark = mark;
        this.finding = finding;
        this.measured = measured;
        this.bound = bound;
        this.rule = rule;
        this.reason = reason;
        this.at = at;
        this.stage = stage;
        this.revision = revision;
        if ((finding == Finding.RULE_BROKEN) != (rule != null)
                || (measured == null) != (bound == null)
                || revision < 0) {
            throw new IllegalArgumentException("a deputy's report fails its check");
        }
    }

    /**
     * Whether the task was stopped on this report.
     *
     * @return true once Porelo stopped it
     */
    public boolean stopped() {
        return stage == Stage.STOPPED;
    }

    /**
     * This report further on.
     *
     * @param now how far it went
     * @return the report
     */
    public ReportedTask reached(final Stage now) {
        return new ReportedTask(
                plan, task, issues, role, by, mark, finding, measured, bound, rule, reason, at, now,
                revision);
    }

    /**
     * This report told by an event of its plan; the first event stays its revision.
     *
     * @param told the event's revision
     * @return the report
     */
    public ReportedTask told(final long told) {
        return revision > 0
                ? this
                : new ReportedTask(
                        plan, task, issues, role, by, mark, finding, measured, bound, rule, reason,
                        at, stage, told);
    }
}
