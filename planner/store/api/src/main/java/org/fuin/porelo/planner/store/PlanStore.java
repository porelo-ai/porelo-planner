package org.fuin.porelo.planner.store;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One project's plan and its events on disk, as revisions and bytes: it knows no plan and no event,
 * only that each event is one line of JSON that starts with its revision. The plan's file is
 * replaced whole; the events are only appended, each append forced before it answers, in segments
 * whose oldest are dropped by the retention, never one above what the plan has taken.
 *
 * <p>A store refuses with {@link Unavailable} and the reason in words when its files are damaged,
 * full or not the account's own; it never guesses a missing event.
 */
public interface PlanStore {

    /**
     * The most bytes one event's line may hold, its newline not counted: a draft's change names all
     * its issues, stories, modes and blockers in one.
     */
    int MOST_EVENT = 256 * 1024;

    /** The most bytes the plan's file may hold. */
    int MOST_PLAN = 16 * 1024 * 1024;

    /** The size at which a segment of the events is closed and a new one begun. */
    int SEGMENT = 1024 * 1024;

    /**
     * One event as kept: its revision and its line, which is one JSON object without a newline
     * whose text starts with {@code {"revision":<revision>,}}. Revision 0 marks an event not
     * numbered yet, which a work record numbers right before it writes and the store never appends.
     *
     * @param revision the event's revision, above 0, or 0 while the record has not numbered it
     * @param line the event's line, UTF-8 JSON
     */
    record Line(long revision, String line) {

        /** The bytes a revision may add to an event's line when it replaces 0. */
        public static final int NUMBER_ROOM = String.valueOf(Long.MAX_VALUE).length() - 1;

        /** Refuses a line that does not start with its own revision or holds a newline. */
        public Line {
            if (revision < 0) {
                throw new IllegalArgumentException(
                        "A revision is 0 while not numbered, else above 0");
            }
            if (!line.startsWith("{\"revision\":" + revision + ",")
                    || line.indexOf('\n') >= 0
                    || line.indexOf('\r') >= 0) {
                throw new IllegalArgumentException(
                        "An event's line is one JSON object that starts with its revision");
            }
            // An event not numbered yet keeps room for the longest revision it may be given.
            final int most = revision == 0 ? MOST_EVENT - NUMBER_ROOM : MOST_EVENT;
            if (line.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > most) {
                throw new IllegalArgumentException("An event's line is over " + most + " bytes");
            }
        }

        /**
         * Whether the event still waits for its revision.
         *
         * @return whether its revision is 0
         */
        public boolean unnumbered() {
            return revision == 0;
        }
    }

    /**
     * What the store holds when it opens: the plan's bytes and the revisions its log keeps.
     *
     * @param plan the plan's file, or null when there is none yet
     * @param oldest the oldest revision the log keeps, 0 when it keeps none
     * @param last the last revision the log keeps, 0 when it keeps none
     */
    record Opened(byte @Nullable [] plan, long oldest, long last) {}

    /**
     * One page of the log.
     *
     * @param lines the events, in revision order, none skipped
     * @param next the revision to read from for the next page, or null when this is the last
     */
    record Page(List<Line> lines, @Nullable Long next) {

        /** Keeps the lines as they are. */
        public Page {
            lines = List.copyOf(lines);
        }
    }

    /**
     * How long and how much of the log is kept below what the plan has taken.
     *
     * @param age a whole segment whose last event is older is dropped
     * @param entries the most events kept
     * @param bytes the most bytes kept
     */
    record Retention(Duration age, long entries, long bytes) {

        /** The work rules' defaults: 7 days, 10,000 events, 16 MiB. */
        public static final Retention DEFAULT =
                new Retention(Duration.ofDays(7), 10_000, 16L * 1024 * 1024);

        /** Refuses a bound that keeps nothing. */
        public Retention {
            Objects.requireNonNull(age);
            if (age.isNegative() || age.isZero() || entries < 1 || bytes < 1) {
                throw new IllegalArgumentException("A retention keeps something");
            }
        }
    }

    /**
     * Opens the store: checks every file as the account's own, cuts a half last line back and
     * checks the log for a gap or an unreadable line before its end.
     *
     * @return what it holds
     * @throws Unavailable when a file is damaged or not the account's own
     */
    Opened open();

    /**
     * Appends events with one write and forces it before it answers; the first follows the last
     * kept. A write that fails, a full disk included, is cut back to the last whole line.
     *
     * @param lines the events, in revision order without a gap
     * @throws Unavailable when the write or its force fails
     * @throws IllegalArgumentException when a revision does not follow, or a line is over {@link
     *     #MOST_EVENT}
     */
    void append(List<Line> lines);

    /**
     * Replaces the plan's file whole, forces it and its directory.
     *
     * @param plan the plan's bytes, at most {@link #MOST_PLAN}
     * @throws Unavailable when a step fails
     */
    void replacePlan(byte[] plan);

    /**
     * Reads the events from a revision on, at most {@code most} bytes of lines a page, at least
     * one.
     *
     * @param since the first revision wanted
     * @param most the most bytes of lines a page holds
     * @return the page; an empty one with no next when {@code since} is above the last
     * @throws Gone when {@code since} lies below the oldest revision kept
     */
    Page read(long since, int most);

    /**
     * Drops the oldest whole segments past the retention, never one that holds a revision above
     * {@code taken}, nor the segment being written.
     *
     * @param taken the last revision the plan's file has taken
     * @param now the time to judge the age by
     * @param retention the bounds
     * @return the oldest revision kept afterwards, 0 when none
     */
    long drop(long taken, Instant now, Retention retention);

    /** The store's files cannot be read or written; the plan is unavailable and says why. */
    final class Unavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** Whether the plan was refused, and that told, when it was opened. */
        private final boolean sinceOpening;

        /**
         * A refusal in words.
         *
         * @param reason why, never a full local path
         */
        public Unavailable(final String reason) {
            this(reason, false);
        }

        /**
         * A refusal in words, which may repeat the one the plan's opening ended with.
         *
         * @param reason why, never a full local path
         * @param sinceOpening whether the plan was refused when it was opened, which was told then
         */
        public Unavailable(final String reason, final boolean sinceOpening) {
            super(reason);
            this.sinceOpening = sinceOpening;
        }

        /**
         * A refusal for a failed step.
         *
         * @param reason why, never a full local path
         * @param cause the failure
         */
        public Unavailable(final String reason, final Throwable cause) {
            super(reason, cause);
            this.sinceOpening = false;
        }

        /**
         * Whether a failure repeats what the plan's opening told, so that it is not told again by
         * each pass that meets the plan.
         *
         * @param failed the failure
         * @return true for a plan refused since it was opened
         */
        public static boolean toldAtOpening(final Throwable failed) {
            return failed instanceof Unavailable refused && refused.sinceOpening;
        }
    }

    /** A revision is no longer kept. */
    final class Gone extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** The oldest revision kept. */
        private final long oldest;

        /**
         * A revision below the oldest kept.
         *
         * @param oldest the oldest revision kept
         */
        public Gone(final long oldest) {
            super("The revision is no longer kept; the oldest kept is " + oldest);
            this.oldest = oldest;
        }

        /**
         * @return the oldest revision kept
         */
        public long oldest() {
            return oldest;
        }
    }
}
