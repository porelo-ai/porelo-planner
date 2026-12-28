package org.fuin.porelo.planner.core.plan;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongFunction;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/**
 * Commits a project's plan events so that none is lost and none is doubled, whatever step a crash
 * stops: a change of a run is committed by the replacement of the work record that carries its
 * events as pending; a change of the plan alone by its line, forced before anything answers. Then
 * what is pending and not in the log is appended and forced, the log is applied to the plan's file
 * up to {@code taken}, and the pending events are cleared by the next write of the work record.
 *
 * <p>Revisions are given under the work record's lock, right before the record or a plan's line is
 * written: one above the highest in the log and pending. Once an event is forced into the log its
 * change counts as committed, even when the plan's file cannot follow at once; the plan is then
 * stale, and every read tries it again and refuses with the reason while it fails. Once the store
 * is found damaged the plan stays unavailable with the reason until the next open.
 */
public final class PlanJournal {

    /** Reads and writes the plan's bytes; the journal knows no plan. */
    public interface Applier {

        /**
         * The last revision a plan's file has taken.
         *
         * @param plan the plan's bytes, or null for none
         * @return the revision, 0 for none
         */
        long taken(byte @Nullable [] plan);

        /**
         * The plan with events applied in order; its {@code taken} is the last event's revision, or
         * stays as it was when there is none.
         *
         * @param plan the plan's bytes, or null for none
         * @param events the events, in revision order, the first one above the plan's taken; empty
         *     when only the oldest revision changed
         * @param oldest the oldest revision the log keeps, which the plan names
         * @return the new plan's bytes
         */
        byte[] apply(byte @Nullable [] plan, List<PlanStore.Line> events, long oldest);

        /**
         * The plan in the form its file has now, where an earlier planner wrote it in an older one;
         * an applier that knows one form alone answers it as it is.
         *
         * @param plan the plan's bytes
         * @return the very bytes given where they have that form, else the plan's new bytes
         * @throws IllegalArgumentException when they cannot be brought to it
         */
        default byte[] current(final byte[] plan) {
            return plan;
        }
    }

    /** Keeps the result of a plan that ended, beside the plan's own files. */
    public interface Results {

        /**
         * Whether an event's line ends its plan, so that its commit keeps the plan's result.
         *
         * @param line the event's line
         * @return true for the plan's end
         */
        boolean ends(PlanStore.Line line);

        /**
         * Keeps the plan's result unless it is kept already; a plan not ended keeps none.
         *
         * @param plan the plan's bytes with every event of the log applied
         * @throws RuntimeException when the result cannot be kept now; the next open tries again
         */
        void keep(byte[] plan);
    }

    private static final System.Logger LOG = System.getLogger(PlanJournal.class.getName());

    /** The most bytes of lines one replay reads at a time. */
    private static final int REPLAY_PAGE = 1024 * 1024;

    private final PlanStore store;
    private final Applier applier;
    private final PlanStore.Retention retention;
    private final Clock clock;
    private final @Nullable Results results;

    private byte @Nullable [] plan;
    private long taken;
    private long oldest;
    private long last;
    private @Nullable String damaged = "The plan has not been opened.";
    private @Nullable String stale;

    /** Whether the last open refused the plan, which its caller tells. */
    private boolean refusedAtOpen;

    /**
     * A journal over a store.
     *
     * @param store the plan's files
     * @param applier reads and writes the plan's bytes
     * @param retention how much of the log is kept below {@code taken}
     * @param clock the time segments are judged by
     */
    public PlanJournal(
            final PlanStore store,
            final Applier applier,
            final PlanStore.Retention retention,
            final Clock clock) {
        this(store, applier, retention, clock, null);
    }

    /**
     * A journal that keeps a plan's result when its end is committed, and a missing one at open.
     *
     * @param store the plan's files
     * @param applier reads and writes the plan's bytes
     * @param retention how much of the log is kept below {@code taken}
     * @param clock the time segments are judged by
     * @param results keeps an ended plan's result once, or null to keep none
     */
    public PlanJournal(
            final PlanStore store,
            final Applier applier,
            final PlanStore.Retention retention,
            final Clock clock,
            final @Nullable Results results) {
        this.results = results;
        this.store = store;
        this.applier = applier;
        this.retention = retention;
        this.clock = clock;
    }

    /**
     * Opens the plan after a start: appends what the work record holds pending and the log does
     * not, and replays the log above {@code taken} into the plan's file. What the record holds
     * unnumbered stays so; only the record's next write numbers it, since that write is its commit.
     *
     * @param pending the events the work record holds pending
     * @return the pending events, unchanged
     * @throws PlanStore.Unavailable when a file is damaged; the plan stays unavailable
     */
    public synchronized List<PlanStore.Line> open(final List<PlanStore.Line> pending) {
        damaged = null;
        stale = null;
        refusedAtOpen = true;
        try {
            final PlanStore.Opened opened = store.open();
            plan = opened.plan();
            oldest = opened.oldest();
            last = opened.last();
            taken = applier.taken(plan);
            if (last < taken) {
                throw new PlanStore.Unavailable(
                        "The plan's log ends at " + last + " below the plan's revision " + taken);
            }
            if (oldest > taken + 1) {
                throw new PlanStore.Unavailable(
                        "The plan's log starts at "
                                + oldest
                                + " above the plan's revision "
                                + taken);
            }
            append(pending.stream().filter(line -> !line.unnumbered()).toList());
            broughtOver();
        } catch (final PlanStore.Unavailable unread) {
            damaged = unread.getMessage();
            throw unread;
        } catch (final IllegalArgumentException unread) {
            damaged = unread.getMessage();
            throw new PlanStore.Unavailable(
                    "The plan's files cannot be read: " + unread.getMessage(), unread);
        }
        refusedAtOpen = false;
        follow();
        // A crash between an end's commit and its result left the result missing: the open keeps
        // it, also when the plan's file had already taken the end.
        keepResult(false);
        return pending;
    }

    /**
     * Whether any of the lines ends its plan; a line that cannot be told counts as one, since the
     * keeper itself keeps nothing for a plan not ended and refuses nothing that stands.
     */
    private boolean ending(final List<PlanStore.Line> lines) {
        final @Nullable Results keeper = results;
        if (keeper == null) {
            return false;
        }
        try {
            return lines.stream().anyMatch(keeper::ends);
        } catch (final RuntimeException untold) {
            return true;
        }
    }

    /**
     * Keeps the plan's result, never failing the commit that stands already: a result that cannot
     * be kept now is left to the next open, which keeps a missing one.
     *
     * @param due whether an end was just committed, so that a plan that cannot follow is told; at
     *     open such a plan refuses its reads with the reason anyway
     */
    private void keepResult(final boolean due) {
        final @Nullable Results keeper = results;
        final byte @Nullable [] bytes = plan;
        if (keeper == null || bytes == null) {
            return;
        }
        if (damaged != null || stale != null) {
            if (!due) {
                return;
            }
            LOG.log(
                    System.Logger.Level.WARNING,
                    "A plan's result is left to the next open: the plan cannot follow its events");
            return;
        }
        try {
            keeper.keep(bytes.clone());
        } catch (final RuntimeException unkept) {
            // The kind alone: the cause may name what no log line should carry.
            LOG.log(
                    System.Logger.Level.WARNING,
                    "A plan's result is left to the next open: {0}",
                    unkept.getClass().getSimpleName());
        }
    }

    /** The lines a record has numbered; the rest wait for the record's next write. */
    private static List<PlanStore.Line> numbered(final List<PlanStore.Line> pending) {
        return pending.stream().filter(line -> !line.unnumbered()).toList();
    }

    /**
     * The pending events a record is about to write: those not numbered yet get the revisions after
     * the highest in the log and pending, and those the log already holds are left out; asked under
     * the record's lock right before it writes, so two writers never share a revision. A record
     * whose plan is unavailable writes its new events unnumbered.
     *
     * @param carried the events this write carries, the new ones of revision 0
     * @return the events to write, the numbered in revision order, then those left unnumbered
     */
    public synchronized List<PlanStore.Line> number(final List<PlanStore.Line> carried) {
        final List<PlanStore.Line> kept = new ArrayList<>();
        final List<PlanStore.Line> fresh = new ArrayList<>();
        for (final PlanStore.Line line : carried) {
            if (line.unnumbered()) {
                fresh.add(line);
            } else if (line.revision() > last && !kept.contains(line)) {
                kept.add(line);
            }
        }
        if (fresh.isEmpty() || damaged != null) {
            // An unavailable plan numbers nothing; the record keeps the new events for the next
            // open of a sound plan, and its own write goes on.
            final List<PlanStore.Line> held = new ArrayList<>(kept);
            held.addAll(fresh);
            return held;
        }
        long next = last;
        for (final PlanStore.Line line : kept) {
            next = Math.max(next, line.revision());
        }
        final List<PlanStore.Line> numbered = new ArrayList<>(kept);
        for (final PlanStore.Line line : fresh) {
            numbered.add(renumbered(line, ++next));
        }
        return numbered;
    }

    /**
     * After a work record carrying pending events was replaced: appends those the log lacks and
     * forces them, then lets the plan's file follow.
     *
     * @param pending the events the written record holds pending
     * @throws PlanStore.Unavailable when the append fails; the events stay pending in the record
     */
    public synchronized void committed(final List<PlanStore.Line> pending) {
        usable();
        final List<PlanStore.Line> numbered = numbered(pending);
        append(numbered);
        follow();
        if (ending(numbered)) {
            keepResult(true);
        }
    }

    /**
     * Commits a change of the plan alone, under the record's lock: its lines get the next
     * revisions, are appended together and forced before this answers, then the plan's file
     * follows.
     *
     * @param lines builds the events' lines, the first for the revision given and each further one
     *     for the next; none changes nothing
     * @param pending the events the work record holds pending, appended first
     * @return the committed lines
     * @throws PlanStore.Unavailable when the append fails; the change is then refused. A result of
     *     the plan's end that cannot be kept refuses nothing: the next open keeps it
     */
    public synchronized List<PlanStore.Line> commit(
            final LongFunction<List<String>> lines, final List<PlanStore.Line> pending) {
        usable();
        final List<PlanStore.Line> numbered = numbered(pending);
        append(numbered);
        long revision = last + 1;
        final List<PlanStore.Line> committed = new ArrayList<>();
        for (final String line : lines.apply(revision)) {
            committed.add(new PlanStore.Line(revision++, line));
        }
        append(committed);
        follow();
        if (ending(numbered) || ending(committed)) {
            keepResult(true);
        }
        return committed;
    }

    /**
     * The pending events a work record still has to carry: those the log does not hold.
     *
     * @param pending the events the work record holds pending
     * @return those above the log's last revision, and those not numbered yet
     */
    public synchronized List<PlanStore.Line> stillPending(final List<PlanStore.Line> pending) {
        return pending.stream()
                .filter(line -> line.unnumbered() || line.revision() > last)
                .toList();
    }

    /**
     * Reads the log from a revision on.
     *
     * @param since the first revision wanted
     * @param most the most bytes of lines a page holds
     * @return the page
     * @throws PlanStore.Gone when the revision is no longer kept
     */
    public synchronized PlanStore.Page read(final long since, final int most) {
        usable();
        return store.read(since, most);
    }

    /**
     * The plan's bytes with every event of the log applied; a plan left stale by a failed write is
     * written again first.
     *
     * @return the bytes, or null when no event was ever kept
     * @throws PlanStore.Unavailable when the plan is damaged, or stale and still cannot be written
     */
    public synchronized byte @Nullable [] plan() {
        usable();
        if (stale != null) {
            follow();
        }
        final String reason = stale;
        if (reason != null) {
            throw new PlanStore.Unavailable(reason);
        }
        return plan == null ? null : plan.clone();
    }

    /**
     * Replaces the plan's file by a change that is none of the plan's own and so has no event; the
     * last revision it took stays. A crash leaves the file as it was or as it is after the change.
     *
     * @param change the file's bytes after the change, made from those with every event applied;
     *     the very bytes given write nothing, and what it throws leaves the file as it was
     * @throws PlanStore.Unavailable when the plan is damaged, stale or not written; the change is
     *     then refused
     */
    public synchronized void rewrite(final UnaryOperator<byte[]> change) {
        final byte[] before = plan();
        if (before == null) {
            throw new PlanStore.Unavailable("The plan has no file yet.");
        }
        final byte[] after = change.apply(before);
        if (after == before) {
            return;
        }
        if (applier.taken(after) != taken) {
            throw new IllegalArgumentException("A change beside the log keeps the revision taken");
        }
        store.replacePlan(after);
        plan = after;
    }

    /**
     * The last revision the log keeps.
     *
     * @return the revision, 0 for none
     */
    public synchronized long last() {
        usable();
        return last;
    }

    private void usable() {
        final String reason = damaged;
        if (reason != null) {
            throw new PlanStore.Unavailable(reason, refusedAtOpen);
        }
    }

    /**
     * Writes a plan's file of an older form in the form it has now, whole beside the old one before
     * it takes its place. A write that fails leaves the old file: the plan is read from memory, and
     * its next change writes it.
     */
    private void broughtOver() {
        final byte @Nullable [] stored = plan;
        if (stored == null) {
            return;
        }
        final byte[] current = applier.current(stored);
        if (current == stored) {
            return;
        }
        plan = current;
        try {
            store.replacePlan(current);
        } catch (final PlanStore.Unavailable unwritten) {
            LOG.log(
                    System.Logger.Level.WARNING,
                    "A plan''s file stays in its older form until the plan''s next change: {0}",
                    unwritten.getMessage());
        }
    }

    /** Appends what the log lacks, refusing a gap between the log and what is pending. */
    private void append(final List<PlanStore.Line> pending) {
        final List<PlanStore.Line> missing = new ArrayList<>();
        long expected = last + 1;
        for (final PlanStore.Line line : pending) {
            if (line.unnumbered()) {
                throw new IllegalArgumentException("A pending event is not numbered");
            }
            if (line.revision() < expected) {
                continue;
            }
            if (line.revision() != expected) {
                damaged =
                        "The plan's pending events skip from "
                                + (expected - 1)
                                + " to "
                                + line.revision();
                throw new PlanStore.Unavailable(damaged);
            }
            missing.add(line);
            expected++;
        }
        if (!missing.isEmpty()) {
            // A failed append is cut back by the store, which refuses until it is opened again
            // when it cannot be; the events stay pending in the record either way.
            store.append(missing);
            last = missing.get(missing.size() - 1).revision();
        }
    }

    /**
     * Lets the plan's file follow the log, then drops what the retention lets go; a failure leaves
     * the plan stale, never the committed events lost.
     */
    private void follow() {
        try {
            replay();
            final long kept = store.drop(taken, clock.instant(), retention);
            if (kept != oldest && kept > 0) {
                oldest = kept;
                final byte[] applied = applier.apply(plan, List.of(), oldest);
                store.replacePlan(applied);
                plan = applied;
            }
            stale = null;
        } catch (final PlanStore.Unavailable refused) {
            stale = "The plan cannot follow its events: " + refused.getMessage();
        } catch (final IllegalArgumentException | IllegalStateException unreadable) {
            // An event the plan cannot take stays so: the plan is damaged until it is mended,
            // and the write that appended it stands.
            damaged = "The plan cannot take its events: " + unreadable.getMessage();
        }
    }

    /** Applies the log above {@code taken} to the plan's file. */
    private void replay() {
        while (taken < last) {
            final PlanStore.Page page;
            try {
                page = store.read(taken + 1, REPLAY_PAGE);
            } catch (final PlanStore.Gone gone) {
                damaged = "The plan's log no longer keeps revision " + (taken + 1);
                throw new PlanStore.Unavailable(damaged);
            }
            if (page.lines().isEmpty() || page.lines().get(0).revision() != taken + 1) {
                damaged = "The plan's log has a gap after revision " + taken;
                throw new PlanStore.Unavailable(damaged);
            }
            final byte[] applied = applier.apply(plan, page.lines(), Math.max(oldest, 1));
            store.replacePlan(applied);
            plan = applied;
            taken = page.lines().get(page.lines().size() - 1).revision();
        }
    }

    /** The same event under another revision; its line starts with its revision by contract. */
    private static PlanStore.Line renumbered(final PlanStore.Line line, final long revision) {
        final String prefix = "{\"revision\":" + line.revision() + ",";
        return new PlanStore.Line(
                revision,
                "{\"revision\":" + revision + "," + line.line().substring(prefix.length()));
    }
}
