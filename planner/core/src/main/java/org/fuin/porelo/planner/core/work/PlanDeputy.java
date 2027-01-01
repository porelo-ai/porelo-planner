package org.fuin.porelo.planner.core.work;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.Role;
import org.jspecify.annotations.Nullable;

/**
 * The deputy of one plan: the task it is now, each time it ran and what it did. It stands in no
 * run, as it belongs to the plan and works no issue.
 *
 * @param current the deputy's task as ordered or running now, or null while none is
 * @param lastStart when the last Start of a deputy of the plan was sent, or null before the first
 * @param ran each time it ran, in their order, the last one open while it runs
 * @param acts each answer and each report of it, in their order
 */
public record PlanDeputy(
        @Nullable Current current, @Nullable Instant lastStart, List<Ran> ran, List<Act> acts) {

    /** The deputy of a plan that started none yet. */
    public static final PlanDeputy NONE = new PlanDeputy(null, null, List.of(), List.of());

    /** Keeps the times and the acts. */
    public PlanDeputy {
        ran = List.copyOf(ran);
        acts = List.copyOf(acts);
    }

    /** Why the planner stops a deputy. */
    public enum Why {
        /** It made no call for two intervals. */
        SILENT,
        /** Its plan ended, or the work rules name no deputy role any more. */
        OVER,
        /** Its certificate ends soon, so a new one takes its place. */
        RENEWED
    }

    /**
     * The deputy's task. Its key stands in the record before its Start is sent, and what it may do
     * and whether it lives follow from that key alone, never from a container's name.
     *
     * @param key the caller key of its Start
     * @param role the role it was started in
     * @param sent when its Start was sent
     * @param task its container, or null while Porelo has not named it
     * @param started when its task was first known to run, or null while it is not
     * @param called when it last called the planner, or null while it never did
     * @param stopAsked when the planner last asked Porelo to stop it, or null while it did not
     * @param why why it is stopped, or null while it is not
     */
    public record Current(
            String key,
            Role role,
            Instant sent,
            @Nullable String task,
            @Nullable Instant started,
            @Nullable Instant called,
            @Nullable Instant stopAsked,
            @Nullable Why why) {

        /** Refuses a blank key and a stop without its reason. */
        public Current {
            if (key.isBlank() || (stopAsked == null) != (why == null)) {
                throw new IllegalArgumentException("a deputy's task fails its check");
            }
        }

        /**
         * A deputy whose Start is about to be sent.
         *
         * @param key the caller key
         * @param role the role
         * @param sent when
         */
        public Current(final String key, final Role role, final Instant sent) {
            this(key, role, sent, null, null, null, null, null);
        }

        /**
         * Whether a task that calls is this deputy. One the planner stops is none any more, also
         * before Porelo confirms it.
         *
         * @param callerKey the key Porelo lists the calling task under
         * @return whether it is
         */
        public boolean is(final String callerKey) {
            return stopAsked == null && key.equals(callerKey);
        }

        Current running(final String container, final Instant now) {
            return new Current(key, role, sent, container, now, called, stopAsked, why);
        }

        Current calledAt(final Instant now) {
            return new Current(key, role, sent, task, started, now, stopAsked, why);
        }

        Current stopping(final Why reason, final Instant now) {
            return new Current(key, role, sent, task, started, called, now, reason);
        }

        Current notAfter(final Instant now) {
            return new Current(
                    key,
                    role,
                    earlier(sent, now),
                    task,
                    started == null ? null : earlier(started, now),
                    called == null ? null : earlier(called, now),
                    stopAsked == null ? null : earlier(stopAsked, now),
                    why);
        }

        Current sentAt(final Instant now) {
            return new Current(key, role, now, task, started, called, stopAsked, why);
        }
    }

    /**
     * One time the deputy ran.
     *
     * @param since since when
     * @param until until when, or null while it runs
     * @param key the caller key of its Start, which Porelo's record of it names; null in an older
     *     work record
     */
    public record Ran(Instant since, @Nullable Instant until, @Nullable String key) {}

    /**
     * One act of the deputy on an issue: an answer, or a report of a finding with its outcome.
     *
     * @param at when
     * @param issue the issue's id
     * @param answer the answer's word, or null for a report
     * @param finding the finding's word, or null for an answer
     * @param outcome the word for what the report led to, or null for an answer
     */
    public record Act(
            Instant at,
            String issue,
            @Nullable String answer,
            @Nullable String finding,
            @Nullable String outcome) {

        /** Refuses what is neither an answer alone nor a whole report. */
        public Act {
            if ((answer == null) == (finding == null) || (finding == null) != (outcome == null)) {
                throw new IllegalArgumentException("a deputy's act fails its check");
            }
        }

        /**
         * An answer.
         *
         * @param at when
         * @param issue the issue's id
         * @param word the answer's word
         * @return the act
         */
        public static Act answer(final Instant at, final String issue, final String word) {
            return new Act(at, issue, word, null, null);
        }

        /**
         * A report.
         *
         * @param at when
         * @param issue the issue's id
         * @param finding the finding's word
         * @param outcome the word for what it led to
         * @return the act
         */
        public static Act report(
                final Instant at, final String issue, final String finding, final String outcome) {
            return new Act(at, issue, null, finding, outcome);
        }
    }

    /**
     * This deputy with a Start about to be sent.
     *
     * @param next the task to start
     * @return the deputy
     */
    public PlanDeputy ordered(final Current next) {
        return new PlanDeputy(next, next.sent(), ran, acts);
    }

    /**
     * This deputy whose Start is about to be sent once more under the same key.
     *
     * @param now when
     * @return the deputy
     */
    public PlanDeputy orderedAgain(final Instant now) {
        return current == null ? this : ordered(current.sentAt(now));
    }

    /**
     * This deputy without a task, as Porelo made none.
     *
     * @param start when the last Start was sent, as the bound on starts counts it
     * @return the deputy
     */
    public PlanDeputy notStarted(final @Nullable Instant start) {
        return new PlanDeputy(null, start, ran, acts);
    }

    /**
     * This deputy whose task is known to run.
     *
     * @param container its container
     * @param now since when
     * @return the deputy
     */
    public PlanDeputy running(final String container, final Instant now) {
        if (current == null || current.task() != null) {
            return this;
        }
        final List<Ran> times = new ArrayList<>(ran);
        times.add(new Ran(now, null, current.key()));
        return new PlanDeputy(current.running(container, now), lastStart, times, acts);
    }

    /**
     * This deputy after a call of its task.
     *
     * @param now when
     * @return the deputy
     */
    public PlanDeputy called(final Instant now) {
        return current == null ? this : new PlanDeputy(current.calledAt(now), lastStart, ran, acts);
    }

    /**
     * This deputy whose stop is asked.
     *
     * @param why why
     * @param now when
     * @return the deputy
     */
    public PlanDeputy stopping(final Why why, final Instant now) {
        return current == null
                ? this
                : new PlanDeputy(current.stopping(why, now), lastStart, ran, acts);
    }

    /**
     * This deputy whose task ended.
     *
     * @param now when
     * @return the deputy
     */
    public PlanDeputy ended(final Instant now) {
        final List<Ran> times = new ArrayList<>(ran);
        if (!times.isEmpty() && times.getLast().until() == null) {
            times.set(
                    times.size() - 1, new Ran(times.getLast().since(), now, times.getLast().key()));
        }
        return new PlanDeputy(null, lastStart, times, acts);
    }

    /**
     * This deputy with one act more.
     *
     * @param act the act
     * @return the deputy
     */
    public PlanDeputy did(final Act act) {
        final List<Act> more = new ArrayList<>(acts);
        more.add(act);
        return new PlanDeputy(current, lastStart, ran, more);
    }

    /**
     * This deputy with none of the times it is judged by ahead of now, where the clock was set back
     * since they were taken; what it did keeps its times.
     *
     * @param now the time now
     * @return the deputy, the same where no time is ahead
     */
    public PlanDeputy notAfter(final Instant now) {
        final List<Ran> times = new ArrayList<>(ran);
        if (!times.isEmpty() && times.getLast().until() == null) {
            times.set(
                    times.size() - 1,
                    new Ran(earlier(times.getLast().since(), now), null, times.getLast().key()));
        }
        final PlanDeputy next =
                new PlanDeputy(
                        current == null ? null : current.notAfter(now),
                        lastStart == null ? null : earlier(lastStart, now),
                        times,
                        acts);
        return next.equals(this) ? this : next;
    }

    private static Instant earlier(final Instant at, final Instant now) {
        return at.isAfter(now) ? now : at;
    }

    /**
     * How many times and acts it keeps.
     *
     * @return the number
     */
    public int kept() {
        return ran.size() + acts.size();
    }

    /**
     * When the oldest of what it keeps was, a time that still runs left out.
     *
     * @return the time, or null where it keeps nothing that may go
     */
    public @Nullable Instant oldest() {
        final @Nullable Instant time =
                ran.isEmpty() || ran.getFirst().until() == null ? null : ran.getFirst().since();
        final @Nullable Instant act = acts.isEmpty() ? null : acts.getFirst().at();
        return time == null || act != null && act.isBefore(time) ? act : time;
    }

    /**
     * This deputy without the oldest of what it keeps.
     *
     * @return the deputy
     */
    public PlanDeputy withoutOldest() {
        final @Nullable Instant oldest = oldest();
        if (oldest == null) {
            return this;
        }
        final boolean act = !acts.isEmpty() && acts.getFirst().at().equals(oldest);
        return new PlanDeputy(
                current,
                lastStart,
                act ? ran : ran.subList(1, ran.size()),
                act ? acts.subList(1, acts.size()) : acts);
    }

    /**
     * This deputy as one write left it, laid onto the deputy as another write left it meanwhile: no
     * act of either is lost.
     *
     * @param seen the deputy the first write began from
     * @param now the deputy as it stands now
     * @return the deputy of both
     */
    public PlanDeputy laidOn(final PlanDeputy seen, final PlanDeputy now) {
        final List<Act> both = new ArrayList<>(now.acts());
        acts.stream().filter(act -> !seen.acts().contains(act)).forEach(both::add);
        final boolean own =
                !java.util.Objects.equals(current, seen.current())
                        || !java.util.Objects.equals(lastStart, seen.lastStart())
                        || !ran.equals(seen.ran());
        return new PlanDeputy(
                own ? current : now.current(),
                own ? lastStart : now.lastStart(),
                own ? ran : now.ran(),
                both);
    }
}
