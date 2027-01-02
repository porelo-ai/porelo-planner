package org.fuin.porelo.planner.core.work;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.Role;
import org.jspecify.annotations.Nullable;

/**
 * The deputy of one plan: the task it is now, each time it ran and what it did. It stands in no
 * run, as it belongs to the plan and works no issue.
 *
 * @param current the deputy's task as ordered or running now, or null while none is
 * @param lastStart when the last Start of a deputy of the plan was sent, or null before the first
 *     and after it was switched on, so the next one waits for no interval
 * @param ran each time it ran, in their order, the last one open while it runs
 * @param acts each answer and each report of it, in their order
 * @param on whether the person wants the plan to have a deputy; an assistant is never switched
 * @param switches each time the person switched it, in their order
 */
public record PlanDeputy(
        @Nullable Current current,
        @Nullable Instant lastStart,
        List<Ran> ran,
        List<Act> acts,
        boolean on,
        List<Switch> switches) {

    /** The deputy of a plan that started none yet and was never switched. */
    public static final PlanDeputy NONE =
            new PlanDeputy(null, null, List.of(), List.of(), false, List.of());

    /** Keeps the times, the acts and the switches. */
    public PlanDeputy {
        ran = List.copyOf(ran);
        acts = List.copyOf(acts);
        switches = List.copyOf(switches);
    }

    /** Why the planner stops a deputy. */
    public enum Why {
        /** It made no call for two intervals. */
        SILENT,
        /** Its plan ended, or the work rules name no deputy role any more. */
        OVER,
        /** Its certificate ends soon, so a new one takes its place. */
        RENEWED,
        /** The person switched the plan's deputy off. */
        SWITCHED_OFF
    }

    /**
     * One time the person switched the deputy.
     *
     * @param at when
     * @param on whether on or off
     */
    public record Switch(Instant at, boolean on) {

        /** Refuses a switch without its time. */
        public Switch {
            Objects.requireNonNull(at, "at");
        }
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
     * @param stopAsked since when it is stopped and has no rights any more, or null while it is
     *     not; Porelo may be asked only after it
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
        return with(next, next.sent());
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
     * This deputy whose repeated Start Porelo did not try, its first Start as it was before.
     *
     * @param before the deputy before that Start was ordered once more
     * @return the deputy; a switch made meanwhile stays
     */
    public PlanDeputy notRepeated(final PlanDeputy before) {
        return current == null || before.current() == null
                ? this
                : with(
                        current.sentAt(before.current().sent()),
                        lastStart == null ? null : before.lastStart());
    }

    /**
     * This deputy as the person switches it. Off ends the rights of the task that stands. On waits
     * for no interval and gives no rights back: what the task before did is settled first.
     *
     * @param to whether on or off
     * @param now when
     * @return the deputy, the very one where it is switched so already
     */
    public PlanDeputy switched(final boolean to, final Instant now) {
        if (to == on) {
            return this;
        }
        final List<Switch> more = new ArrayList<>(switches);
        more.add(new Switch(now, to));
        final @Nullable Current next =
                !to && current != null && current.why() == null
                        ? current.stopping(Why.SWITCHED_OFF, now)
                        : current;
        return new PlanDeputy(next, to ? null : lastStart, ran, acts, to, more);
    }

    private PlanDeputy with(final @Nullable Current next, final @Nullable Instant start) {
        return new PlanDeputy(next, start, ran, acts, on, switches);
    }

    /**
     * This deputy without a task, as Porelo made none.
     *
     * @param start when the last Start was sent, as the bound on starts counts it
     * @return the deputy; one switched on since its Start was ordered waits for no interval
     */
    public PlanDeputy notStarted(final @Nullable Instant start) {
        return with(null, lastStart == null ? null : start);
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
        return new PlanDeputy(
                current.running(container, now), lastStart, times, acts, on, switches);
    }

    /**
     * This deputy after a call of its task.
     *
     * @param now when
     * @return the deputy
     */
    public PlanDeputy called(final Instant now) {
        return current == null ? this : with(current.calledAt(now), lastStart);
    }

    /**
     * This deputy whose stop is asked.
     *
     * @param why why
     * @param now when
     * @return the deputy
     */
    public PlanDeputy stopping(final Why why, final Instant now) {
        return current == null ? this : with(current.stopping(why, now), lastStart);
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
        return new PlanDeputy(null, lastStart, times, acts, on, switches);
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
        return new PlanDeputy(current, lastStart, ran, more, on, switches);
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
                        acts,
                        on,
                        switches);
        return next.equals(this) ? this : next;
    }

    private static Instant earlier(final Instant at, final Instant now) {
        return at.isAfter(now) ? now : at;
    }

    /**
     * How many times, acts and switches it keeps.
     *
     * @return the number
     */
    public int kept() {
        return ran.size() + acts.size() + switches.size();
    }

    /**
     * When the oldest of what it keeps was, a time that still runs left out.
     *
     * @return the time, or null where it keeps nothing that may go
     */
    public @Nullable Instant oldest() {
        return Stream.of(oldestRan(), oldestAct(), oldestSwitch())
                .filter(Objects::nonNull)
                .min(Comparator.naturalOrder())
                .orElse(null);
    }

    private @Nullable Instant oldestRan() {
        return ran.isEmpty() || ran.getFirst().until() == null ? null : ran.getFirst().since();
    }

    private @Nullable Instant oldestAct() {
        return acts.isEmpty() ? null : acts.getFirst().at();
    }

    private @Nullable Instant oldestSwitch() {
        return switches.isEmpty() ? null : switches.getFirst().at();
    }

    /**
     * This deputy without the oldest of what it keeps; whether it is switched on stays.
     *
     * @return the deputy
     */
    public PlanDeputy withoutOldest() {
        final @Nullable Instant oldest = oldest();
        if (oldest == null) {
            return this;
        }
        if (oldest.equals(oldestAct())) {
            return new PlanDeputy(
                    current, lastStart, ran, acts.subList(1, acts.size()), on, switches);
        }
        return oldest.equals(oldestRan())
                ? new PlanDeputy(current, lastStart, ran.subList(1, ran.size()), acts, on, switches)
                : new PlanDeputy(
                        current, lastStart, ran, acts, on, switches.subList(1, switches.size()));
    }

    /**
     * This deputy as one write left it, laid onto the deputy as another write left it meanwhile: no
     * act and no switch of either is lost.
     *
     * @param seen the deputy the first write began from
     * @param now the deputy as it stands now
     * @return the deputy of both
     */
    public PlanDeputy laidOn(final PlanDeputy seen, final PlanDeputy now) {
        final boolean own =
                !Objects.equals(current, seen.current())
                        || !Objects.equals(lastStart, seen.lastStart())
                        || !ran.equals(seen.ran());
        final PlanDeputy task = own ? this : now;
        return new PlanDeputy(
                task.current(),
                task.lastStart(),
                task.ran(),
                both(acts, seen.acts(), now.acts()),
                on == seen.on() ? now.on() : on,
                both(switches, seen.switches(), now.switches()));
    }

    private static <T> List<T> both(final List<T> mine, final List<T> seen, final List<T> now) {
        final List<T> both = new ArrayList<>(now);
        mine.stream().filter(each -> !seen.contains(each)).forEach(both::add);
        return both;
    }
}
