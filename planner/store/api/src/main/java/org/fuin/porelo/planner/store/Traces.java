package org.fuin.porelo.planner.store;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * The steps of the planner's work told to whoever traces it, or to nobody. It names the steps and
 * what may be said of them, so no store and no loop knows what traces it, and none can say anything
 * else: every value is a name the code chose, a number, or a name of the project's settings, never
 * a text of an item, an address or a token.
 *
 * <p>There is one tracer for the process, as there is one planner.
 */
public final class Traces {

    /** A step of the planner's work. */
    public enum Kind {
        /** A read of a followed project on the planner's schedule. */
        POLL,
        /** A read of the whole board. */
        WHOLE_READ,
        /** A group of commands written to its store. */
        SAVE,
        /** A call of the issue tracker's adapter. */
        ADAPTER,
        /** A call of porelod. */
        PORELOD,
        /** A run of git. */
        GIT,
        /** A run of Porelo's helper that lends the token. */
        TOKEN,
        /** A part of a call's time; outside every other step none. */
        PART,
        /** One pass of a loop or a timer. */
        PASS
    }

    /** What may be said of a step. */
    public enum Fact {
        /** A repository of the project's settings. */
        REPOSITORY("porelo.repository"),
        /** The host of the forge, never more of its address. */
        HOST("server.address"),
        /** How the step ended: {@code ok} or the refusal's name. */
        OUTCOME("porelo.call.outcome"),
        /** The contract's service of a call. */
        SERVICE("rpc.service"),
        /** The contract's operation of a call. */
        METHOD("rpc.method"),
        /** What a poll did. */
        BRANCH("porelo.planner.branch"),
        /** Why the board is read whole. */
        REASON("porelo.planner.reason"),
        /** What the adapter was asked for. */
        VIEW("porelo.planner.view"),
        /** Which part of a call's time. */
        PART("porelo.planner.part"),
        /** How many commands a call carried. */
        COMMANDS("porelo.planner.commands"),
        /** How many items a poll changed. */
        ITEMS("porelo.planner.items"),
        /** How long the tracker asked to wait. */
        RETRY_AFTER("porelo.http.retry_after_seconds");

        private final String key;

        Fact(final String key) {
            this.key = key;
        }

        /**
         * Answers the attribute's key.
         *
         * @return the key
         */
        public String key() {
            return key;
        }
    }

    /** What a poll did. */
    public enum Branch {
        /** The board held is answered: nothing changed. */
        SERVED("served"),
        /** The change check's own answer was laid on the board held. */
        LOOK("look"),
        /** The board was read whole. */
        WHOLE("whole"),
        /** The tracker asked to wait, or a failed read's wait has not passed. */
        WAITED("waited");

        private final String word;

        Branch(final String word) {
            this.word = word;
        }
    }

    /** A step under way on the thread that began it, ended there by closing it. */
    public interface Step extends AutoCloseable {

        /**
         * Says something of the step.
         *
         * @param fact what is said
         * @param value a name the code or the project's settings chose
         */
        void says(Fact fact, String value);

        /**
         * Says a number of the step.
         *
         * @param fact what is said
         * @param value the number
         */
        void says(Fact fact, long value);

        /**
         * Says that the step failed, by the name of its refusal or error alone; the first name said
         * stays.
         *
         * @param name the name, never the error's words
         */
        void failed(String name);

        /**
         * Links the step to a place another step was at.
         *
         * @param place the place, as {@link Traces#here()} gave it
         */
        void linked(@Nullable Object place);

        @Override
        void close();
    }

    /** Whoever traces the steps. */
    public interface Tracer {

        /**
         * Begins a step under the one under way on this thread, or a trace of its own.
         *
         * @param kind the step
         * @param name its name, which the code chose
         * @param alone whether it begins a trace of its own whatever is under way
         * @return the step
         */
        Step begin(Kind kind, String name, boolean alone);

        /**
         * Tells a part of a call that ended just now on this thread.
         *
         * @param name the part's name
         * @param nanos how long it took
         */
        void took(String name, long nanos);

        /**
         * Answers the step under way on this thread.
         *
         * @return the step for {@link Step#linked}, or null when none is
         */
        @Nullable Object here();

        /**
         * Answers the step under way on this thread as one that waits for another.
         *
         * @return the step for {@link #waits}, the same each time, or null when none is recorded
         */
        @Nullable Object waiting();

        /**
         * Links a step that waits to the one it waits for, from whichever thread knows both first.
         *
         * @param waiting the one that waits, as {@link #waiting()} gave it
         * @param place the other, as {@link #here()} gave it
         */
        void waits(Object waiting, Object place);

        /**
         * Has a task run under the step under way on this thread, wherever it runs.
         *
         * @param task the task
         * @return the task to run there
         */
        Runnable carrying(Runnable task);

        /**
         * Answers what a program started now is given in its environment to go on with the trace.
         *
         * @return the variables, empty without a trace
         */
        Map<String, String> environment();
    }

    private static final Step NO_STEP =
            new Step() {
                @Override
                public void says(final Fact fact, final String value) {}

                @Override
                public void says(final Fact fact, final long value) {}

                @Override
                public void failed(final String name) {}

                @Override
                public void linked(final @Nullable Object place) {}

                @Override
                public void close() {}
            };

    private static final AtomicReference<@Nullable Tracer> TRACER = new AtomicReference<>();

    /** The poll under way on this thread. */
    private static final ThreadLocal<@Nullable Step> POLLING = new ThreadLocal<>();

    private Traces() {}

    /**
     * Answers a step nobody is told of.
     *
     * @return the step
     */
    public static Step none() {
        return NO_STEP;
    }

    /**
     * Has the steps told to a tracer from now on.
     *
     * @param tracer the tracer
     */
    public static void tracedBy(final Tracer tracer) {
        TRACER.set(tracer);
    }

    /**
     * Has the steps told to a tracer no longer; another's that took its place stays.
     *
     * @param tracer the tracer
     */
    public static void untraced(final Tracer tracer) {
        TRACER.compareAndSet(tracer, null);
    }

    /**
     * Begins a step under the one under way on this thread, or a trace of its own when none is.
     *
     * @param kind the step
     * @param name its name, which the code chose
     * @return the step, closed on this thread
     */
    public static Step begin(final Kind kind, final String name) {
        final Tracer tracer = TRACER.get();
        return tracer == null ? NO_STEP : tracer.begin(kind, name, false);
    }

    /**
     * Tells a part of a call that ended just now on this thread.
     *
     * @param name the part's name, which the code chose
     * @param nanos how long it took
     */
    static void took(final String name, final long nanos) {
        final Tracer tracer = TRACER.get();
        if (tracer != null) {
            tracer.took(name, nanos);
        }
    }

    /**
     * Runs one pass of a loop or a timer as a trace of its own, so no pass is taken into the trace
     * of whoever woke the loop, nor into the pass before it.
     *
     * @param name the pass's name, which the code chose
     * @param pass the pass, whose failure passes on by its class's name
     * @param <T> what it answers
     * @return what it answered
     */
    public static <T extends @Nullable Object> T pass(final String name, final Supplier<T> pass) {
        return alone(Kind.PASS, name, pass);
    }

    /**
     * Runs a poll as a trace of its own.
     *
     * @param poll the poll
     */
    public static void poll(final Runnable poll) {
        Traces.<@Nullable Object>alone(
                Kind.POLL,
                "planner.poll",
                () -> {
                    poll.run();
                    return null;
                });
    }

    /**
     * Makes each task handed to a thread of its own one pass, whoever handed it.
     *
     * @param name the pass's name, which the code chose
     * @param pass the task
     * @return the task to run there
     */
    public static Runnable passing(final String name, final Runnable pass) {
        return () ->
                Traces.<@Nullable Object>pass(
                        name,
                        () -> {
                            pass.run();
                            return null;
                        });
    }

    private static <T extends @Nullable Object> T alone(
            final Kind kind, final String name, final Supplier<T> work) {
        final Tracer tracer = TRACER.get();
        if (tracer == null) {
            return work.get();
        }
        try (Step step = tracer.begin(kind, name, true)) {
            final @Nullable Step before = POLLING.get();
            if (kind == Kind.POLL) {
                POLLING.set(step);
            }
            try {
                return work.get();
            } catch (final RuntimeException | Error failed) {
                step.failed(failed.getClass().getSimpleName());
                throw failed;
            } finally {
                if (before == null) {
                    POLLING.remove();
                } else {
                    POLLING.set(before);
                }
            }
        }
    }

    /**
     * Says what the poll under way on this thread did; outside a poll nothing.
     *
     * @param branch what it did
     */
    public static void polled(final Branch branch) {
        final @Nullable Step poll = POLLING.get();
        if (poll != null) {
            poll.says(Fact.BRANCH, branch.word);
        }
    }

    /**
     * Says how many items the poll under way on this thread changed; outside a poll nothing.
     *
     * @param items their number
     */
    public static void laid(final int items) {
        final @Nullable Step poll = POLLING.get();
        if (poll != null) {
            poll.says(Fact.ITEMS, items);
        }
    }

    /**
     * Runs a step, a failure of it named by its class alone.
     *
     * @param kind the step
     * @param name its name, which the code chose
     * @param work the work
     * @param <T> what it answers
     * @return what it answered
     */
    public static <T extends @Nullable Object> T during(
            final Kind kind, final String name, final java.util.function.Function<Step, T> work) {
        try (Step step = begin(kind, name)) {
            try {
                return work.apply(step);
            } catch (final RuntimeException | Error failed) {
                step.failed(failed.getClass().getSimpleName());
                throw failed;
            }
        }
    }

    /**
     * Answers the step under way on this thread, for another to be linked to it.
     *
     * @return the step, or null when none is
     */
    public static @Nullable Object here() {
        final Tracer tracer = TRACER.get();
        return tracer == null ? null : tracer.here();
    }

    /**
     * Work others wait for, on whatever thread it runs. Each that waits is linked to it once, as
     * soon as it waits and the work's step has begun, whichever comes first: a call may be answered
     * long before the work ends, and a step that ended takes no link.
     */
    public static final class Awaited {

        /** Where the work stands, or null while it has not begun or nobody traces it. */
        private @Nullable Object place;

        /** Who waits, each once; null while nobody does. */
        private @Nullable Set<Object> waiters;

        /** Says that the work begins, as the step under way on this thread. */
        public void begins() {
            final Tracer tracer = TRACER.get();
            final @Nullable Object here = tracer == null ? null : tracer.here();
            if (tracer == null || here == null) {
                return;
            }
            synchronized (this) {
                place = here;
                if (waiters != null) {
                    waiters.forEach(waiting -> tracer.waits(waiting, here));
                }
            }
        }

        /** Says that the step under way on this thread waits for the work from now on. */
        public void waits() {
            final Tracer tracer = TRACER.get();
            final @Nullable Object waiting = tracer == null ? null : tracer.waiting();
            if (tracer == null || waiting == null) {
                return;
            }
            synchronized (this) {
                if (waiters == null) {
                    waiters = Collections.newSetFromMap(new IdentityHashMap<>());
                }
                if (waiters.add(waiting) && place != null) {
                    tracer.waits(waiting, place);
                }
            }
        }
    }

    /**
     * Has a task another thread runs while its caller waits for it run under the caller's step;
     * never for work that goes on without the caller.
     *
     * @param task the task
     * @return the task to run there
     */
    public static Runnable carrying(final Runnable task) {
        final Tracer tracer = TRACER.get();
        return tracer == null ? task : tracer.carrying(task);
    }

    /**
     * Answers what a program started now is given in its environment to go on with the trace.
     *
     * @return the variables, empty without a trace
     */
    public static Map<String, String> environment() {
        final Tracer tracer = TRACER.get();
        return tracer == null ? Map.of() : tracer.environment();
    }
}
