package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.IssueSet;
import org.fuin.porelo.issues.api.view.Related;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.CallTimes;
import org.jspecify.annotations.Nullable;

/**
 * The saves that have one turn of a board together: what they ask of the tracker goes out in shared
 * calls, while each runs on its own thread and is judged and answered alone. A call goes out once
 * every one of them asks for something or is through: first the reads, all issues read by name in
 * one, then the writes, every batch in one.
 */
final class JoinedSaves {

    /** What one save asks, until it is answered. */
    private abstract static class Ask<R> {
        private @Nullable R answer;
        private @Nullable Throwable failed;
        private boolean answered;

        /** The tokens the sending thread was handed, which the answer's words may hold. */
        private List<String> tokens = List.of();

        /** Asks the tracker for this save alone. */
        abstract R alone();

        void answer(final R given) {
            answer = given;
        }

        void ask() {
            try {
                answer = alone();
            } catch (final RuntimeException | Error e) {
                failed = e;
            }
        }
    }

    private static final class Read<R> extends Ask<R> {
        private final Supplier<R> read;

        Read(final Supplier<R> read) {
            this.read = read;
        }

        @Override
        R alone() {
            return read.get();
        }
    }

    private static final class Named extends Ask<IssueSet> {
        private final View.Issues view;
        private final Function<View.Issues, IssueSet> read;

        Named(final View.Issues view, final Function<View.Issues, IssueSet> read) {
            this.view = view;
            this.read = read;
        }

        @Override
        IssueSet alone() {
            return read.apply(view);
        }
    }

    private static final class Write extends Ask<List<BatchResult>> {
        private final List<Batch> batches;
        private final Function<List<Batch>, List<BatchResult>> write;

        Write(final List<Batch> batches, final Function<List<Batch>, List<BatchResult>> write) {
            this.batches = batches;
            this.write = write;
        }

        @Override
        List<BatchResult> alone() {
            return write.apply(batches);
        }
    }

    private final LongSupplier nanos;

    /** How many of the saves may still ask for something; guarded by this. */
    private int under;

    /** What waits to go out; guarded by this. */
    private final List<Ask<?>> asks = new ArrayList<>();

    /**
     * Joins saves.
     *
     * @param saves how many
     * @param nanos a monotonic clock in nanoseconds
     */
    JoinedSaves(final int saves, final LongSupplier nanos) {
        this.under = saves;
        this.nanos = nanos;
    }

    /** Tells that one of the saves asks for nothing more here: the others wait for it no longer. */
    synchronized void left() {
        under--;
        notifyAll();
    }

    /**
     * Reads issues by name, in one read with what the other saves read so.
     *
     * @param view the issues
     * @param read reads such a view
     * @return this save's issues alone
     */
    IssueSet issues(final View.Issues view, final Function<View.Issues, IssueSet> read) {
        return asked(new Named(view, read));
    }

    /**
     * Reads anything else, before the writes of the other saves.
     *
     * @param read the read
     * @param <R> what it answers
     * @return its answer
     */
    <R> R read(final Supplier<R> read) {
        return asked(new Read<>(read));
    }

    /**
     * Writes batches, in one call with those of the other saves.
     *
     * @param batches this save's batches
     * @param write writes batches
     * @return the results of this save's batches alone, in their order
     */
    List<BatchResult> execute(
            final List<Batch> batches, final Function<List<Batch>, List<BatchResult>> write) {
        return asked(new Write(batches, write));
    }

    private <R> R asked(final Ask<R> mine) {
        synchronized (this) {
            asks.add(mine);
            notifyAll();
        }
        while (true) {
            final List<Ask<?>> round = awaited(mine);
            if (round.isEmpty()) {
                break;
            }
            try {
                ask(round);
            } finally {
                final List<String> tokens = CallHold.handedOut();
                synchronized (this) {
                    for (final Ask<?> each : round) {
                        each.tokens = tokens;
                        each.answered = true;
                    }
                    notifyAll();
                }
            }
        }
        mine.tokens.forEach(CallHold::handed);
        final Throwable failed = mine.failed;
        if (failed instanceof Error error) {
            throw error;
        }
        if (failed instanceof RuntimeException refused) {
            throw refused;
        }
        return Objects.requireNonNull(mine.answer, "A shared call left a save unanswered.");
    }

    /**
     * Waits until the ask is answered, and then answers none, or until every save asks for
     * something, and then answers what goes out next, for the caller to send. An interrupt ends no
     * wait: the call under way for this save may write, and its answer tells what stands.
     */
    private List<Ask<?>> awaited(final Ask<?> mine) {
        boolean interrupted = false;
        final long since = nanos.getAsLong();
        try {
            synchronized (this) {
                while (!mine.answered && asks.size() < under) {
                    try {
                        wait();
                    } catch (final InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (mine.answered) {
                    return List.of();
                }
                final List<Ask<?>> reads =
                        asks.stream().filter(each -> !(each instanceof Write)).toList();
                final List<Ask<?>> round = reads.isEmpty() ? List.copyOf(asks) : reads;
                asks.removeAll(round);
                return round;
            }
        } finally {
            CallTimes.waitedForTurn(nanos.getAsLong() - since);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void ask(final List<Ask<?>> round) {
        final List<Named> named = new ArrayList<>();
        final List<Write> writes = new ArrayList<>();
        for (final Ask<?> each : round) {
            switch (each) {
                case Named one -> named.add(one);
                case Write one -> writes.add(one);
                default -> each.ask();
            }
        }
        if (named.size() == 1) {
            named.getFirst().ask();
        } else if (!named.isEmpty()) {
            read(named);
        }
        if (writes.size() == 1) {
            writes.getFirst().ask();
        } else if (!writes.isEmpty()) {
            write(writes);
        }
    }

    // ---- the reads ----

    private static void read(final List<Named> named) {
        final Set<IssueRef> refs = new LinkedHashSet<>();
        final Set<Related> with = EnumSet.noneOf(Related.class);
        for (final Named each : named) {
            refs.addAll(each.view.refs());
            with.addAll(each.view.with());
        }
        final IssueSet read;
        try {
            read = named.getFirst().read.apply(new View.Issues(List.copyOf(refs), with));
        } catch (final RuntimeException | Error e) {
            if (e instanceof TrackerException refused && !ofEveryCall(refused.failure())) {
                // It may be over one save's issue: the others are read without it.
                named.forEach(Ask::ask);
            } else {
                named.forEach(each -> ((Ask<?>) each).failed = e);
            }
            return;
        }
        named.forEach(each -> each.answer(partOf(read, each.view)));
    }

    /** Whether a failure is of the tracker or the access, so any other call would meet it too. */
    private static boolean ofEveryCall(final Failure failure) {
        return failure instanceof Failure.RateLimited
                || failure instanceof Failure.Unreachable
                || failure instanceof Failure.CredentialRefused
                || failure instanceof Failure.NotLoaded;
    }

    /** What a view would have answered alone, out of a read of more. */
    private static IssueSet partOf(final IssueSet read, final View.Issues view) {
        final Map<IssueRef, Issue> part = new LinkedHashMap<>();
        for (final IssueRef ref : view.refs()) {
            final Issue issue = read.issues().get(ref);
            if (issue == null) {
                continue;
            }
            part.put(ref, issue);
            final IssueRef parent = issue.parent();
            if (view.with().contains(Related.CHILDREN)) {
                put(read, issue.children(), part);
            }
            if (parent != null && view.with().contains(Related.PARENT)) {
                put(read, List.of(parent), part);
            }
            if (parent != null && view.with().contains(Related.SIBLINGS)) {
                read.issues().values().stream()
                        .filter(each -> parent.equals(each.parent()))
                        .forEach(each -> part.put(each.ref(), each));
            }
            if (view.with().contains(Related.BLOCKERS)) {
                final Deque<IssueRef> chain = new ArrayDeque<>(issue.blockedBy());
                final Set<IssueRef> followed = new LinkedHashSet<>();
                while (!chain.isEmpty()) {
                    final IssueRef blocker = chain.poll();
                    final Issue found = read.issues().get(blocker);
                    if (followed.add(blocker) && found != null) {
                        chain.addAll(found.blockedBy());
                    }
                }
                put(read, followed, part);
            }
        }
        return new IssueSet(part, read.missing().stream().filter(view.refs()::contains).toList());
    }

    private static void put(
            final IssueSet read, final Collection<IssueRef> refs, final Map<IssueRef, Issue> into) {
        for (final IssueRef ref : refs) {
            final Issue issue = read.issues().get(ref);
            if (issue != null) {
                into.put(ref, issue);
            }
        }
    }

    // ---- the writes ----

    /**
     * Sends every save's batches in one call. Two saves may name their batches alike, so each goes
     * out under a name of its own and its result comes back under the one its save gave it.
     */
    private static void write(final List<Write> writes) {
        final List<Batch> all = new ArrayList<>();
        for (int save = 0; save < writes.size(); save++) {
            for (final Batch batch : writes.get(save).batches) {
                all.add(
                        new Batch(
                                new BatchId((save + 1) + "/" + batch.id().value()),
                                batch.expectations(),
                                batch.commands()));
            }
        }
        final List<BatchResult> results;
        try {
            results = writes.getFirst().write.apply(all);
            boolean ofThese = results.size() == all.size();
            for (int at = 0; ofThese && at < all.size(); at++) {
                ofThese = results.get(at).batch().equals(all.get(at).id());
            }
            if (!ofThese) {
                throw new IllegalStateException(
                        "The tracker answered other batches than were sent.");
            }
        } catch (final RuntimeException | Error e) {
            // No answer: each save is told so and looked up by itself.
            writes.forEach(each -> ((Ask<?>) each).failed = e);
            return;
        }
        int at = 0;
        for (final Write each : writes) {
            final List<BatchResult> own = new ArrayList<>();
            for (final Batch batch : each.batches) {
                own.add(named(results.get(at++), batch.id()));
            }
            each.answer(List.copyOf(own));
        }
    }

    private static BatchResult named(final BatchResult result, final BatchId id) {
        return switch (result) {
            case BatchResult.Written written ->
                    new BatchResult.Written(
                            id,
                            written.commands(),
                            written.created(),
                            written.comments(),
                            written.issues());
            case BatchResult.Conflict conflict ->
                    new BatchResult.Conflict(id, conflict.changed(), conflict.issues());
            case BatchResult.NotWritten not ->
                    new BatchResult.NotWritten(id, not.command(), not.why());
        };
    }
}
