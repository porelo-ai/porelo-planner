package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;

/**
 * A tracker that answers as an adapter with one line to GitHub does: one call at a time in the
 * order they came, each for as long as such a call was measured to take. Its times are drawn with a
 * fixed seed, the nth call of a kind always the same, so two runs differ only in what the planner
 * does.
 *
 * <p>The times measured hold the adapter's pace toward GitHub; what is kept here besides is its
 * lower bound, so calls that become shorter or fewer never write faster than GitHub allows.
 */
final class PacedTracker implements IssueTracker {

    /** The least time between the begin of two writes. */
    static final Duration BETWEEN_WRITES = Duration.ofSeconds(1);

    /** The most issues and comments made within a minute. */
    static final int MADE_A_MINUTE = 80;

    private static final long MINUTE = Duration.ofMinutes(1).toNanos();

    /**
     * One call, with its times on the clock given.
     *
     * @param thread the thread that made it
     * @param write whether it was a call of execute
     * @param batches the ids of its batches, joined; empty for a read
     * @param items the planner's ids of the issues its commands name
     * @param asked when it was made
     * @param begun when it had the line
     * @param ended when it was answered
     */
    record Made(
            Thread thread,
            boolean write,
            String batches,
            Set<String> items,
            long asked,
            long begun,
            long ended) {}

    private final IssueTracker tracker;
    private final StandInClock clock;
    private final LongSupplier nanos;
    private final BusiestDay load;
    private final long seed;
    private final boolean walks;

    private final ReentrantLock line = new ReentrantLock(true);

    // Guarded by the line.
    private final Map<String, Random> draws = new HashMap<>();
    private final Deque<Long> contents = new ArrayDeque<>();
    private final Set<IssueRef> unread = new HashSet<>();
    private final List<Made> made = new ArrayList<>();
    private boolean wroteBefore;
    private long wroteAt;
    private boolean walkDue;

    /**
     * Makes the tracker.
     *
     * @param tracker holds the board and answers at once
     * @param clock lets a call's time pass
     * @param nanos the time now in nanoseconds, as the clock counts what it lets pass
     * @param load holds the times measured
     * @param seed the draws' seed
     * @param walks whether the first write after a create walks the whole board, as the adapter
     *     does that does not count its own new item
     */
    PacedTracker(
            final IssueTracker tracker,
            final StandInClock clock,
            final LongSupplier nanos,
            final BusiestDay load,
            final long seed,
            final boolean walks) {
        this.tracker = tracker;
        this.clock = clock;
        this.nanos = nanos;
        this.load = load;
        this.seed = seed;
        this.walks = walks;
    }

    @Override
    public <R> R read(final View<R> view, final Progress progress) {
        final long asked = nanos.getAsLong();
        line.lock();
        try {
            final long begun = nanos.getAsLong();
            if (view instanceof View.Issues issues) {
                // An issue made a moment ago is read from GitHub, any other from the adapter's
                // cache.
                pass(drawn(unread.removeAll(Set.copyOf(issues.refs())) ? "read-made" : "read"));
            }
            final R answer = tracker.read(view, progress);
            made.add(
                    new Made(
                            Thread.currentThread(),
                            false,
                            "",
                            Set.of(),
                            asked,
                            begun,
                            nanos.getAsLong()));
            return answer;
        } finally {
            line.unlock();
        }
    }

    @Override
    public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
        final long asked = nanos.getAsLong();
        line.lock();
        try {
            final int contained = contents(batches);
            paced(contained);
            final long begun = nanos.getAsLong();
            wroteBefore = true;
            wroteAt = begun;
            for (int at = 0; at < contained; at++) {
                contents.add(begun);
            }
            pass(drawn(kind(batches)) + (walks && walkDue ? drawn("walk") : 0));
            final List<BatchResult> results = tracker.execute(batches, within);
            walkDue = false;
            for (final BatchResult result : results) {
                if (result instanceof BatchResult.Written written && !written.created().isEmpty()) {
                    walkDue = true;
                    unread.addAll(written.created().values());
                }
            }
            made.add(
                    new Made(
                            Thread.currentThread(),
                            true,
                            String.join(
                                    "+", batches.stream().map(each -> each.id().value()).toList()),
                            items(batches),
                            asked,
                            begun,
                            nanos.getAsLong()));
            return results;
        } finally {
            line.unlock();
        }
    }

    /** Takes the calls made since the last take, in the order they were answered. */
    List<Made> take() {
        line.lock();
        try {
            final List<Made> taken = List.copyOf(made);
            made.clear();
            return taken;
        } finally {
            line.unlock();
        }
    }

    /** Whether a thread waits for the call under way to be answered. */
    boolean awaited(final Thread thread) {
        return line.hasQueuedThread(thread);
    }

    private void paced(final int contained) {
        if (wroteBefore) {
            waitUntil(wroteAt + BETWEEN_WRITES.toNanos());
        }
        while (!contents.isEmpty() && contents.size() + contained > MADE_A_MINUTE) {
            waitUntil(contents.removeFirst() + MINUTE);
        }
    }

    private void waitUntil(final long at) {
        final long left = at - nanos.getAsLong();
        if (left > 0) {
            clock.pass(Duration.ofNanos(left));
        }
    }

    private void pass(final long millis) {
        clock.pass(Duration.ofMillis(millis));
    }

    private long drawn(final String what) {
        return load.time(what)
                .drawn(draws.computeIfAbsent(what, key -> new Random(seed * 31 + key.hashCode())));
    }

    private static int contents(final List<Batch> batches) {
        return (int)
                commands(batches).stream()
                        .filter(
                                each ->
                                        each instanceof Command.CreateIssue
                                                || each instanceof Command.AddComment)
                        .count();
    }

    private static List<Command> commands(final List<Batch> batches) {
        return batches.stream().flatMap(batch -> batch.commands().stream()).toList();
    }

    private static Set<String> items(final List<Batch> batches) {
        final Set<String> items = new LinkedHashSet<>();
        for (final Command command : commands(batches)) {
            if (command instanceof Command.OnIssue on && on.issue() instanceof IssueRef ref) {
                items.add(StandInTracker.idOf(ref.value()));
            }
        }
        return items;
    }

    /** The row of times a call of execute is drawn from, by what its commands write. */
    static String kind(final List<Batch> batches) {
        final List<Command> commands = commands(batches);
        for (final Command command : commands) {
            if (command instanceof Command.CreateIssue create) {
                return org.fuin.porelo.planner.store.issues.IssueMapping.STORY_TYPE.equals(
                                create.type())
                        ? "write-story"
                        : "write-issue";
            }
        }
        if (any(commands, Command.MoveTo.class)) {
            return "write-queued";
        }
        if (any(commands, Command.SetChildren.class) || any(commands, Command.SetParent.class)) {
            return "write-members";
        }
        if (any(commands, Command.SetBlockers.class)) {
            return "write-blockers";
        }
        if (any(commands, Command.SetTitle.class) || any(commands, Command.SetBody.class)) {
            return "write-text";
        }
        return batches.size() > 1 ? "write-many" : "write-fields";
    }

    private static boolean any(final List<Command> commands, final Class<?> kind) {
        return commands.stream().anyMatch(kind::isInstance);
    }
}
