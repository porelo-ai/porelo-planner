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

    /**
     * How often as long as with one save's batch a shared call of two, four and eight takes, by
     * what the batches write: the means of two rounds measured at GitHub with the adapter's own
     * calls. A kind that was not measured grows as the slowest one did.
     */
    private static final Map<String, double[]> GROWTH =
            Map.of(
                    "write-queued", new double[] {1.06, 1.15, 1.26},
                    "write-fields", new double[] {1.17, 1.41, 1.45},
                    "write-text", new double[] {1.58, 1.99, 2.34},
                    "write-comment", new double[] {1.00, 1.23, 2.15},
                    "write-blockers", new double[] {1.24, 1.28, 1.40},
                    "write-reopened", new double[] {1.21, 1.66, 2.63});

    private static final double[] SLOWEST = {1.99, 2.97, 4.25};

    /**
     * How much of its slowest kind's time a call of several kinds takes more, however many they
     * are: the most of five mixes measured at GitHub, each the mean of three rounds.
     */
    private static final double OTHER_KINDS = .29;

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
    private int sharedPastTheirTime;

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
            final long given = nanos.getAsLong();
            paced(contained);
            final long begun = nanos.getAsLong();
            wroteBefore = true;
            wroteAt = begun;
            for (int at = 0; at < contained; at++) {
                contents.add(begun);
            }
            pass(time(batches) + (walks && walkDue ? drawn("walk") : 0));
            if (saves(batches).size() > 1 && nanos.getAsLong() - given > within.toNanos()) {
                sharedPastTheirTime++;
            }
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

    /** How many calls shared by several saves took longer than the time they were given. */
    int sharedPastTheirTime() {
        line.lock();
        try {
            return sharedPastTheirTime;
        } finally {
            line.unlock();
        }
    }

    /**
     * The time a call takes: of one save as measured that day; of several, for each kind of save
     * the time of one and what more batches add to a median one. Kinds beside each other take as
     * long as the slowest of them and a little more. A long time of that day holds a wait in the
     * adapter, which a shared call is taken to meet once, not once for each batch.
     */
    private long time(final List<Batch> batches) {
        final List<List<Batch>> saves = saves(batches);
        if (saves.size() == 1) {
            return drawn(kind(batches));
        }
        final Map<String, Integer> kinds = new java.util.TreeMap<>();
        final Map<String, String> grows = new HashMap<>();
        for (final List<Batch> save : saves) {
            final String kind = kind(save);
            kinds.merge(kind, save.size(), Integer::sum);
            grows.merge(kind, growing(save, kind), (one, other) -> one.equals(other) ? one : "");
        }
        double slowest = 0;
        double beside = 0;
        for (final Map.Entry<String, Integer> kind : kinds.entrySet()) {
            final long median = load.time(kind.getKey()).median();
            final double millis =
                    drawn(kind.getKey())
                            + median * (growth(grows.get(kind.getKey()), kind.getValue()) - 1);
            if (millis > slowest) {
                slowest = millis;
                beside = kinds.size() > 1 ? median * OTHER_KINDS : 0;
            }
        }
        return Math.round(slowest + beside);
    }

    /** The batches of each save, which a shared call names by the save's place before a slash. */
    private static List<List<Batch>> saves(final List<Batch> batches) {
        final Map<String, List<Batch>> saves = new java.util.LinkedHashMap<>();
        for (final Batch batch : batches) {
            final java.util.regex.Matcher shared = SHARED.matcher(batch.id().value());
            saves.computeIfAbsent(
                            shared.lookingAt() ? shared.group() : "", save -> new ArrayList<>())
                    .add(batch);
        }
        return List.copyOf(saves.values());
    }

    private static final java.util.regex.Pattern SHARED = java.util.regex.Pattern.compile("\\d+/");

    /** The kind whose measured growth a save's batches follow. */
    private static String growing(final List<Batch> save, final String kind) {
        final List<Command> commands = commands(save);
        if (any(commands, Command.Close.class)) {
            return "write-closed";
        }
        if (any(commands, Command.Reopen.class)) {
            return "write-reopened";
        }
        return commands.stream().allMatch(Command.AddComment.class::isInstance)
                ? "write-comment"
                : kind;
    }

    /** How often as long as one batch so many take, straight between the measured counts. */
    static double growth(final @org.jspecify.annotations.Nullable String kind, final int batches) {
        final double[] measured = GROWTH.getOrDefault(kind == null ? "" : kind, SLOWEST);
        if (batches <= 2) {
            return batches <= 1 ? 1 : measured[0];
        }
        if (batches <= 4) {
            return measured[0] + (measured[1] - measured[0]) * (batches - 2) / 2;
        }
        return measured[1] + (measured[2] - measured[1]) * (batches - 4) / 4;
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
