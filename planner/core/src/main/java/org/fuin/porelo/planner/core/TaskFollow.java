package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Report;
import org.jspecify.annotations.Nullable;

/**
 * Turns what Porelo's records say of the tasks the planner started into the events of its runs: a
 * task is STARTED once its record stands, ENDED or STOPPED once the record names an end, LANDED
 * once its work left the gate. A task a restart of the host interrupted is no end while Porelo
 * holds it, waits for it or has it back; one Porelo cannot bring back is an end that did not
 * finish, with Porelo's reason. What a run has been told is read from the saved offers, so a
 * restart takes an end that came meanwhile once and tells nothing twice. A look that could not be
 * read tells nothing, and a task missing from a look that was read is no event: only a record's end
 * is an end.
 */
public final class TaskFollow {

    private final Predicate<String> own;

    private final Saves saves;

    private final String machine;

    private final Clock clock;

    private final Set<String> told = new HashSet<>();

    /**
     * A follow of one planner's tasks.
     *
     * @param own whether a key is one of the planner's offers; no other task is followed
     * @param saves what the runs hold of an offer
     * @param machine the name of the machine the planner and its tasks run on
     * @param clock tells when a task that cannot come back is taken as ended, since its record
     *     names no end
     */
    public TaskFollow(
            final Predicate<String> own,
            final Saves saves,
            final String machine,
            final Clock clock) {
        this.own = own;
        this.saves = saves;
        this.machine = machine;
        this.clock = clock;
    }

    /** What the runs hold of an offer. */
    public interface Saves {

        /**
         * The state of an offer the key names.
         *
         * @param key the offer's id, the key its task was started with
         * @return its state, or null when no run holds such an offer
         */
        @Nullable Standing standing(String key);
    }

    /**
     * What a run holds of an offer.
     *
     * @param status the offer's status: OFFERED, STARTED, ENDED, STOPPED or VOID
     * @param landed whether its work's landing is recorded
     * @param machine the machine the offer's task was started on, or null while none is recorded
     * @param known the commits earlier runs of the same task are known to have landed as, which
     *     Porelo lists for the task still
     */
    public record Standing(
            String status, boolean landed, @Nullable String machine, Set<String> known) {

        /** Keeps the commits. */
        public Standing {
            known = Set.copyOf(known);
        }

        /**
         * A state of an offer whose task landed nothing in an earlier run.
         *
         * @param status the offer's status
         * @param landed whether its landing is recorded
         * @param machine the machine the offer's task was started on, or null while none is
         *     recorded
         */
        public Standing(final String status, final boolean landed, final @Nullable String machine) {
            this(status, landed, machine, Set.of());
        }

        /**
         * A state of an offer with no machine recorded.
         *
         * @param status the offer's status
         * @param landed whether its landing is recorded
         */
        public Standing(final String status, final boolean landed) {
            this(status, landed, null);
        }
    }

    /** One look at the tasks of a project: read, or not. */
    public sealed interface Look permits Seen, Unreadable {}

    /**
     * A look that was read whole.
     *
     * @param records every record Porelo answered for the project; each alone says whether its task
     *     ended and how, what the end left to tell and where its work landed
     */
    public record Seen(List<TaskRecord> records) implements Look {

        /** Keeps the tasks. */
        public Seen {
            records = List.copyOf(records);
        }
    }

    /**
     * A look that could not be read, so nothing of it is known.
     *
     * @param why why, for the log
     */
    public record Unreadable(String why) implements Look {}

    /**
     * An event of a task, to be reported to its run.
     *
     * @param task the task's own name, which the run binds its offer to
     * @param report the report, whose offer is the task's key
     */
    public record Followed(String task, Report report) {}

    /**
     * Takes one look and hands each event it shows to the sink, in the order the task lived; an
     * event the sink refused is not told and stops the look, so the next one shows it again.
     *
     * @param look what was seen
     * @param sink takes each event
     */
    public synchronized void take(final Look look, final Consumer<Followed> sink) {
        if (!(look instanceof Seen seen)) {
            return;
        }
        for (final Followed event : events(seen)) {
            sink.accept(event);
            told.add(event.report().offer() + ' ' + event.report().event());
        }
    }

    private List<Followed> events(final Seen seen) {
        final List<Followed> events = new ArrayList<>();
        for (final TaskRecord record : seen.records()) {
            final TaskRecord.Closing closing = record.closing();
            final List<NextStep.Landing> landed = closing == null ? List.of() : closing.landed();
            final String key = record.callerKey();
            if (key == null || !own.test(key) || record.name().isEmpty()) {
                // A record whose task identity is gone names no task to bind, so its offer waits.
                continue;
            }
            final Standing standing = saves.standing(key);
            if (standing == null) {
                continue;
            }
            String status = standing.status();
            if (status.equals("OFFERED") && !told(key, Event.STARTED)) {
                events.add(event(record, standing, Event.STARTED, null, List.of()));
                status = "STARTED";
            }
            final TaskRecord.End end = record.end();
            if (status.equals("STARTED") && end != null) {
                final Followed finish =
                        finish(record, standing, closing == null ? null : closing.detail(), end);
                if (finish != null) {
                    events.add(finish);
                    status = finish.report().event().name();
                }
            }
            if (status.equals("STARTED")
                    && end == null
                    && record.afterRestart() == TaskRecord.AfterRestart.NOT_BACK
                    && !told(key, Event.ENDED)) {
                events.add(event(record, standing, Event.ENDED, cannotComeBack(record), List.of()));
                status = "ENDED";
            }
            final List<NextStep.Landing> fresh =
                    landed.stream().filter(l -> !standing.known().contains(l.commit())).toList();
            if (status.equals("ENDED")
                    && !standing.landed()
                    && !fresh.isEmpty()
                    && end == TaskRecord.End.DONE
                    && !told(key, Event.LANDED)) {
                events.add(event(record, standing, Event.LANDED, null, fresh));
            }
        }
        return events;
    }

    private @Nullable Followed finish(
            final TaskRecord record,
            final Standing standing,
            final @Nullable Ended detail,
            final TaskRecord.End end) {
        if (end == TaskRecord.End.STOPPED || end == TaskRecord.End.REMOVED) {
            return told(record.callerKey(), Event.STOPPED)
                    ? null
                    : event(record, standing, Event.STOPPED, null, List.of());
        }
        if (told(record.callerKey(), Event.ENDED)) {
            return null;
        }
        if (detail == null && end == TaskRecord.End.DONE) {
            // What the agent answered is not in the record yet: the end is taken once it is, never
            // made up. A failed run has no answer to wait for.
            return null;
        }
        final Ended read =
                detail == null
                        ? new Ended(String.valueOf(record.endedAt()), false, "", "", 0)
                        : new Ended(
                                String.valueOf(record.endedAt()),
                                end == TaskRecord.End.DONE,
                                detail.why(),
                                detail.answer(),
                                detail.unpushed(),
                                List.of(),
                                detail.outcome());
        final Ended ended = detail != null && detail.nothingPushed() ? read.pushedNothing() : read;
        return event(record, standing, Event.ENDED, ended, List.of());
    }

    /**
     * The end of a task Porelo cannot bring back: its record names none, and nothing finished, so
     * the person is asked with Porelo's reason and no rework is offered by itself. A task that is
     * held, waiting or a person's keeps its lane, and one that is back goes on as the same task.
     * The person may resume or start the task by hand afterwards; that run lands and ends like any
     * other, so a later landing is taken though this end did not finish.
     *
     * <p>The reason is Porelo's words, so it is cut to what an end may say and cleared of control
     * characters here: a reason the intake refused would be offered again at every pass and hold
     * the lane for ever.
     */
    private Ended cannotComeBack(final TaskRecord record) {
        final String why = printable(record.afterRestartWhy());
        return new Ended(
                clock.instant().toString(),
                false,
                why.isBlank() ? "The task could not be brought back after the restart." : why,
                "",
                0);
    }

    /** Words cut to the most an end may say, a line break kept and any other control blanked. */
    private static String printable(final @Nullable String words) {
        if (words == null) {
            return "";
        }
        final StringBuilder kept = new StringBuilder();
        int count = 0;
        for (int at = 0; at < words.length() && count < WorkEnds.MOST_TEXT; count++) {
            final int point = words.codePointAt(at);
            at += Character.charCount(point);
            kept.appendCodePoint(Character.isISOControl(point) && point != '\n' ? ' ' : point);
        }
        return kept.toString().strip();
    }

    private boolean told(final @Nullable String key, final Event event) {
        return told.contains(key + " " + event);
    }

    private Followed event(
            final TaskRecord record,
            final Standing standing,
            final Event event,
            final @Nullable Ended ended,
            final List<NextStep.Landing> landed) {
        return new Followed(
                record.name(),
                new Report(
                        String.valueOf(record.callerKey()),
                        event,
                        record.task(),
                        standing.machine() == null ? machine : standing.machine(),
                        ended,
                        landed,
                        null,
                        event == Event.STARTED ? record.startedAt() : null));
    }
}
