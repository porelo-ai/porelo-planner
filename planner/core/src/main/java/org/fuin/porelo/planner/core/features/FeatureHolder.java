package org.fuin.porelo.planner.core.features;

import java.time.Instant;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.features.FeatureLocks.Feature;
import org.jspecify.annotations.Nullable;

/**
 * Holds each feature of this computer while a plan of any project needs it: one hold and one reason
 * per feature for the whole planner. A hold that was refused is asked for again whenever the needs
 * are judged; what runs goes on meanwhile.
 *
 * <p>Its own lock guards short steps alone: a project's record is read before it, never under it.
 */
public final class FeatureHolder implements AutoCloseable {

    /** Calls back once at a time. */
    @FunctionalInterface
    public interface Alarm {

        /**
         * Sets the alarm.
         *
         * @param when the time
         * @param then what to run then, on a thread of the alarm's
         * @return takes the alarm back
         */
        Runnable at(Instant when, Runnable then);
    }

    private final FeatureLocks locks;

    private final Executor looks;

    private final Alarm alarm;

    private final Consumer<String> told;

    private final Set<Place> places = new LinkedHashSet<>();

    private final Map<Feature, Holding> held = new EnumMap<>(Feature.class);

    /** What was told last of a feature not held, so it is told once. */
    private final Map<Feature, String> refused = new EnumMap<>(Feature.class);

    /** The keys of the tasks Porelo lists by their project, or null while none was ever read. */
    private @Nullable Map<String, Set<String>> listed;

    private int releasing;

    /** Those of them in projects this computer hosts. */
    private int releasingHere;

    private @Nullable Instant armed;

    private Runnable disarm = () -> {};

    private boolean closed;

    private record Holding(FeatureLocks.Hold hold, String why) {}

    /**
     * A holder that holds nothing yet.
     *
     * @param locks the locks
     * @param looks runs the looks nobody waits for, never on the caller's thread, which may hold a
     *     work record's lock
     * @param alarm calls back when a plan ends by its time
     * @param told takes one line for the log
     */
    public FeatureHolder(
            final FeatureLocks locks,
            final Executor looks,
            final Alarm alarm,
            final Consumer<String> told) {
        this.locks = locks;
        this.looks = looks;
        this.alarm = alarm;
        this.told = told;
    }

    /**
     * A holder that never holds anything and reads no record, as for the mock mode.
     *
     * @return the holder
     */
    public static FeatureHolder none() {
        return new FeatureHolder(
                FeatureLocks.NONE, look -> {}, (when, then) -> () -> {}, line -> {});
    }

    /**
     * Makes the place of a project just being opened; a project opened anew gets another.
     *
     * @param project the project's name
     * @param hostedHere whether this computer hosts it
     * @return its place, needing nothing until it is looked at
     */
    public Place place(final String project, final boolean hostedHere) {
        final Place place = new Place(project, hostedHere);
        synchronized (this) {
            if (closed) {
                place.gone = true;
            } else {
                places.add(place);
            }
        }
        return place;
    }

    /**
     * Takes Porelo's list of tasks, by which a task that is over is known to be gone.
     *
     * @param keys the keys of the tasks listed, by their project
     * @param anew whether it is the first list of a connection, before which anything may have
     *     happened, so each open project is looked at
     */
    public void listed(final Map<String, Set<String>> keys, final boolean anew) {
        final List<Place> again;
        synchronized (this) {
            listed = Map.copyOf(keys);
            settle();
            again = places.stream().filter(place -> anew || place.now.unread() > 0).toList();
        }
        again.forEach(Place::soon);
    }

    /** Lets every feature go and holds none from now on. */
    @Override
    public synchronized void close() {
        closed = true;
        places.forEach(place -> place.gone = true);
        places.clear();
        releasing = 0;
        releasingHere = 0;
        settle();
    }

    /** Holds what is needed now and lets go what is not; under this object's lock. */
    private void settle() {
        final List<LockNeeds.Need> needs = needs();
        for (final Feature feature : Feature.values()) {
            settle(feature, why(feature, needs));
        }
        arm();
    }

    private @Nullable String why(final Feature feature, final List<LockNeeds.Need> needs) {
        return LockNeeds.why(feature, needs, feature == Feature.FORGE ? releasingHere : releasing);
    }

    private void releases(final boolean here, final int more) {
        releasing += more;
        if (here) {
            releasingHere += more;
        }
    }

    private List<LockNeeds.Need> needs() {
        final @Nullable Map<String, Set<String>> tasks = listed;
        return places.stream()
                .map(
                        place ->
                                LockNeeds.of(
                                        place.now,
                                        place.hostedHere,
                                        tasks == null
                                                ? null
                                                : tasks.getOrDefault(place.project, Set.of())))
                .toList();
    }

    private void settle(final Feature feature, final @Nullable String why) {
        final @Nullable Holding holding = held.get(feature);
        if (why == null) {
            refused.remove(feature);
            if (holding != null) {
                held.remove(feature);
                holding.hold().close();
            }
        } else if (holding == null) {
            take(feature, why);
        } else if (!holding.why().equals(why)) {
            holding.hold().why(why);
            held.put(feature, new Holding(holding.hold(), why));
        }
    }

    /** Asks for a feature once; under this object's lock. */
    private FeatureLocks.Outcome take(final Feature feature, final String why) {
        FeatureLocks.Outcome outcome;
        try {
            outcome = locks.hold(feature, why);
        } catch (final RuntimeException failed) {
            outcome = new FeatureLocks.CannotCheck(String.valueOf(failed));
        }
        final @Nullable String refusal =
                switch (outcome) {
                    case FeatureLocks.Held now -> {
                        held.put(feature, new Holding(now.hold(), why));
                        yield null;
                    }
                    case FeatureLocks.NotInstalled none -> null;
                    case FeatureLocks.BeingTakenOut out -> "it is being taken out";
                    case FeatureLocks.CannotCheck unknown -> unknown.reason();
                };
        if (refusal == null) {
            refused.remove(feature);
        } else if (!refusal.equals(refused.put(feature, refusal))) {
            told.accept(
                    "The feature "
                            + feature.id()
                            + " is not held for "
                            + why
                            + ", and is asked for again: "
                            + refusal);
        }
        return outcome;
    }

    /** Sets the one alarm at the first end of a running plan; under this object's lock. */
    private void arm() {
        final @Nullable Instant first =
                places.stream()
                        .map(place -> place.now.end())
                        .filter(Objects::nonNull)
                        .min(Instant::compareTo)
                        .orElse(null);
        if (Objects.equals(first, armed)) {
            return;
        }
        disarm.run();
        armed = first;
        disarm = first == null ? () -> {} : alarm.at(first, () -> ended(first));
    }

    /** Looks again at each project with a plan whose end has come. */
    private void ended(final Instant end) {
        final List<Place> over;
        synchronized (this) {
            if (!end.equals(armed)) {
                return;
            }
            // Free to be set again, should a look find the plan still running.
            armed = null;
            disarm = () -> {};
            over =
                    places.stream()
                            .filter(
                                    place -> {
                                        final @Nullable Instant its = place.now.end();
                                        return its != null && !its.isAfter(end);
                                    })
                            .toList();
        }
        over.forEach(Place::soon);
    }

    /** One open project, until it is closed; a look that outlasts it changes nothing. */
    public final class Place {

        private final String project;

        private final AtomicBoolean waits = new AtomicBoolean();

        private volatile Supplier<PlansNow> plans = () -> PlansNow.NONE;

        // All below under the holder's lock.
        private boolean hostedHere;

        private PlansNow now = PlansNow.NONE;

        private long begun;

        private long stored;

        private boolean gone;

        private Place(final String project, final boolean hostedHere) {
            this.project = project;
            this.hostedHere = hostedHere;
        }

        /**
         * Says how the project's plans are read.
         *
         * @param read reads them without waiting for a writer
         */
        public void reads(final Supplier<PlansNow> read) {
            plans = read;
        }

        /** Reads the project's plans and holds or lets go what that changes; it never fails. */
        public void look() {
            if (locks == FeatureLocks.NONE) {
                return;
            }
            final long look;
            synchronized (FeatureHolder.this) {
                if (gone) {
                    return;
                }
                look = ++begun;
            }
            PlansNow read;
            try {
                read = plans.get();
            } catch (final RuntimeException failed) {
                told.accept(
                        "The plans of a project were not read for the features they need, which"
                                + " are held: "
                                + failed);
                read = PlansNow.UNREADABLE;
            }
            synchronized (FeatureHolder.this) {
                // A look that began later saw what this one saw, and perhaps more.
                if (gone || look < stored) {
                    return;
                }
                stored = look;
                now = read;
                settle();
            }
        }

        /** Looks on another thread; calls that come before that look begins share it. */
        public void soon() {
            if (locks == FeatureLocks.NONE || !waits.compareAndSet(false, true)) {
                return;
            }
            try {
                looks.execute(
                        () -> {
                            waits.set(false);
                            look();
                        });
            } catch (final RejectedExecutionException stopping) {
                waits.set(false);
            }
        }

        /**
         * Says whether this computer hosts the project.
         *
         * @param here whether it does
         */
        public void hostedHere(final boolean here) {
            synchronized (FeatureHolder.this) {
                if (!gone && hostedHere != here) {
                    hostedHere = here;
                    settle();
                }
            }
        }

        /**
         * Holds the homeserver for the release of a plan, beside whatever else it is held for, and
         * the forge where this computer hosts the project; the homeserver alone decides the answer.
         * Never called under a work record's lock.
         *
         * @return the release's hold, or {@code BeingTakenOut} or {@code CannotCheck}, when no plan
         *     may be released; a homeserver without a lock file is nobody's to take out, so the
         *     release goes on
         */
        public Asked release() {
            synchronized (FeatureHolder.this) {
                if (closed) {
                    return new Unknown("The planner is stopping.");
                }
                final boolean here = hostedHere;
                releases(here, 1);
                final @Nullable Holding before = held.get(Feature.MATRIX);
                final FeatureLocks.Outcome outcome;
                if (before == null) {
                    outcome =
                            take(
                                    Feature.MATRIX,
                                    Objects.requireNonNull(why(Feature.MATRIX, needs())));
                } else {
                    outcome = new FeatureLocks.Held(before.hold());
                    settle(Feature.MATRIX, why(Feature.MATRIX, needs()));
                }
                return switch (outcome) {
                    case FeatureLocks.Held now -> started(here, true);
                    case FeatureLocks.NotInstalled none -> started(here, false);
                    case FeatureLocks.BeingTakenOut out -> {
                        releases(here, -1);
                        yield new Removed();
                    }
                    case FeatureLocks.CannotCheck unknown -> {
                        releases(here, -1);
                        yield new Unknown(unknown.reason());
                    }
                };
            }
        }

        private Releasing started(final boolean here, final boolean locked) {
            settle(Feature.FORGE, why(Feature.FORGE, needs()));
            return new Releasing(this, here, locked);
        }

        /** Forgets the project's need, whatever look of it is still under way. */
        public void close() {
            synchronized (FeatureHolder.this) {
                gone = true;
                if (places.remove(this)) {
                    settle();
                }
            }
        }

        private void released(final boolean here) {
            try {
                // The new plan's own need first, so no moment passes with the plan and no hold.
                look();
            } finally {
                synchronized (FeatureHolder.this) {
                    if (!closed) {
                        releases(here, -1);
                        settle();
                    }
                }
            }
        }
    }

    /** What became of asking for the homeserver for a release. */
    public sealed interface Asked {}

    /** The homeserver is being taken out: no plan is released. */
    public record Removed() implements Asked {}

    /**
     * It cannot be said whether the homeserver stays: no plan is released.
     *
     * @param reason why
     */
    public record Unknown(String reason) implements Asked {}

    /** The homeserver held for a release, let go once the project's need was looked at anew. */
    public static final class Releasing implements Asked, AutoCloseable {

        private final Place place;

        private final AtomicBoolean done = new AtomicBoolean();

        private final boolean here;

        private final boolean locked;

        private Releasing(final Place place, final boolean here, final boolean locked) {
            this.place = place;
            this.here = here;
            this.locked = locked;
        }

        /**
         * Whether the homeserver's lock is held; without one its removal may have just ended.
         *
         * @return false when there is no lock file
         */
        public boolean locked() {
            return locked;
        }

        @Override
        public void close() {
            if (done.compareAndSet(false, true)) {
                place.released(here);
            }
        }
    }
}
