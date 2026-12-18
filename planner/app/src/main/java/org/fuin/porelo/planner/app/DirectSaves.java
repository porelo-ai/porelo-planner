package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Rebasing;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The queue of a project whose store writes a group under its own lock, all or none: a queued group
 * is written on the call, and how it ended is kept for the newest groups, so a save's state is read
 * the same way as one an outbox keeps. Nothing is held for a resend: a group the store refused
 * stays refused, with its reason.
 */
final class DirectSaves implements CommandQueue, HeldSaves {

    /** The most groups whose end is kept. */
    static final int MOST_KEPT = CommandOutbox.MOST_WRITTEN;

    private static final Logger LOG = LoggerFactory.getLogger(DirectSaves.class);

    private final String project;

    private final CommandQueue direct;

    private final Clock clock;

    /** How each group ended, by its id, the oldest first. */
    private final Map<String, Ended> ended = new LinkedHashMap<>();

    private final KeptKeys keys;

    /**
     * How one group ended.
     *
     * @param saved the group as written whole, or null when it was stopped
     * @param stopped why it was stopped, or null when it was written whole
     * @param items the items it writes
     */
    private record Ended(
            CommandOutbox.@Nullable Saved saved,
            @Nullable SaveFailure stopped,
            List<String> items) {}

    /**
     * Keeps the ends of the groups the given queue writes.
     *
     * @param project the project's checked name
     * @param direct the queue that writes a group on the call
     * @param clock when a group is written
     */
    DirectSaves(final String project, final CommandQueue direct, final Clock clock) {
        this.project = project;
        this.direct = direct;
        this.clock = clock;
        this.keys = KeptKeys.inMemory(project, clock);
    }

    @Override
    public KeptKeys keys() {
        return keys;
    }

    @Override
    public CommandOutcome submit(final CommandGroup group) {
        return kept(group, direct.submit(group));
    }

    @Override
    public CommandOutcome queue(final CommandGroup group) {
        final CommandOutcome outcome = direct.submit(group);
        if (outcome instanceof CommandOutcome.Refused refused
                && refused.cause() instanceof Error error) {
            // Goes on to the caller as a planner that dies: what it left due is settled at the next
            // start, never taken here for a refusal.
            throw error;
        }
        return kept(group, outcome);
    }

    /** Keeps how a group ended, so its state is read by its id and by its caller's key. */
    private CommandOutcome kept(final CommandGroup group, final CommandOutcome outcome) {
        final List<String> items =
                group.commands().stream().map(Rebasing::target).distinct().toList();
        final Ended end =
                switch (outcome) {
                    case CommandOutcome.Done done ->
                            new Ended(
                                    new CommandOutbox.Saved(
                                            group.id(),
                                            group.window(),
                                            clock.instant(),
                                            done.board() == null
                                                    ? ""
                                                    : done.board().revision().value(),
                                            items,
                                            Map.of()),
                                    null,
                                    items);
                    case CommandOutcome.Refused refused ->
                            new Ended(
                                    null,
                                    refused.cause() instanceof RuntimeException cause
                                            ? SaveFailure.of(cause)
                                            : new SaveFailure("SaveFailed", "", List.of()),
                                    items);
                    case CommandOutcome.Held held ->
                            new Ended(
                                    null,
                                    new SaveFailure("SaveHeld", held.why(), List.of()),
                                    items);
                };
        final CommandOutbox.@Nullable Saved saved = end.saved();
        if (saved != null) {
            LOG.info(
                    "Saved group {} of project {} as revision {}",
                    LogText.of(group.id()),
                    LogText.of(project),
                    LogText.of(saved.revision()));
        }
        keep(group.id(), end);
        return outcome;
    }

    /** Keeps how a group ended, the newest {@link #MOST_KEPT} kept. */
    private void keep(final String group, final Ended end) {
        final List<String> left = new java.util.ArrayList<>();
        synchronized (ended) {
            ended.put(group, end);
            while (ended.size() > MOST_KEPT) {
                final String oldest = ended.keySet().iterator().next();
                ended.remove(oldest);
                left.add(oldest);
            }
        }
        keys.left(left);
    }

    @Override
    public boolean wroteOnCall(
            final String group,
            final String revision,
            final List<String> items,
            final @Nullable SaveFailure stopped) {
        final List<String> each = List.copyOf(new java.util.LinkedHashSet<>(items));
        keep(
                group,
                new Ended(
                        stopped != null
                                ? null
                                : new CommandOutbox.Saved(
                                        group, "", clock.instant(), revision, each, Map.of()),
                        stopped,
                        each));
        return true;
    }

    @Override
    public Basis seenBy(final String window, final Basis seen, final Board board) {
        return direct.seenBy(window, seen, board);
    }

    @Override
    public CommandOutcome submitUnread(final CommandGroup group) {
        return kept(group, direct.submitUnread(group));
    }

    @Override
    public @Nullable Board readAfter(final Set<String> written) {
        return direct.readAfter(written);
    }

    @Override
    public void forget(final String group) {
        direct.forget(group);
    }

    @Override
    public Optional<CommandOutbox.Saved> written(final String group) {
        synchronized (ended) {
            final @Nullable Ended end = ended.get(group);
            return end == null ? Optional.empty() : Optional.ofNullable(end.saved());
        }
    }

    @Override
    public Optional<Stopped> stopped(final String group) {
        synchronized (ended) {
            final @Nullable Ended end = ended.get(group);
            if (end == null) {
                return Optional.empty();
            }
            final @Nullable SaveFailure why = end.stopped();
            return why == null ? Optional.empty() : Optional.of(new Stopped(why, end.items()));
        }
    }

    @Override
    public List<CommandOutbox.Group> groups() {
        return List.of();
    }

    @Override
    public CommandOutcome resend(final String group) {
        throw new IllegalStateException("The project keeps no group " + group + ".");
    }

    @Override
    public void drop(final String group) {
        throw new IllegalStateException("The project keeps no group " + group + ".");
    }

    @Override
    public RefusedEventResave runs() {
        return NO_RUNS;
    }
}
