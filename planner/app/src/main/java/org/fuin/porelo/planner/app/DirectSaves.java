package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.EndedSave;
import org.fuin.porelo.planner.store.EndedSaves;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.Rebasing;
import org.fuin.porelo.planner.store.StatesBefore;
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

    private final SaveSteps steps = new SaveSteps();

    /** The board the store holds, read for where a group's items come from. */
    private final Supplier<Board> board;

    /** Held over one group's write and its number, so the saves are numbered as they were made. */
    private final ReentrantLock writing = new ReentrantLock(true);

    /** The newest saves that ended, in order; guarded by {@link #ended}. */
    private final Deque<EndedSave> numbered = new ArrayDeque<>();

    /** The number of the newest save that ended; guarded by {@link #ended}. */
    private long newest;

    /** The items the group being written moves; guarded by {@link #ended}. */
    private Set<String> open = Set.of();

    /** The saves as they are read, numbered in memory: a reader raises the count past its own. */
    private final EndedSaves saves =
            new EndedSaves() {
                @Override
                public Since since(final long after) {
                    synchronized (ended) {
                        final @Nullable EndedSave oldest = numbered.peekFirst();
                        return new Since(
                                numbered.stream().filter(each -> each.number() > after).toList(),
                                newest,
                                oldest != null && after < oldest.number() - 1,
                                open,
                                Map.of());
                    }
                }

                @Override
                public void past(final long number) {
                    synchronized (ended) {
                        newest = Math.max(newest, number);
                    }
                }
            };

    /**
     * How one group ended.
     *
     * @param saved the group as written whole, or null when it was stopped
     * @param stopped why it was stopped, or null when it was written whole
     * @param items the items it writes; of one stopped with a part written, those that stand
     * @param stands whether a write of it stands
     */
    private record Ended(
            CommandOutbox.@Nullable Saved saved,
            @Nullable SaveFailure stopped,
            List<String> items,
            boolean stands) {}

    /**
     * Keeps the ends of the groups the given queue writes.
     *
     * @param project the project's checked name
     * @param direct the queue that writes a group on the call
     * @param clock when a group is written
     * @param board reads the board the store holds
     */
    DirectSaves(
            final String project,
            final CommandQueue direct,
            final Clock clock,
            final Supplier<Board> board) {
        this.project = project;
        this.direct = direct;
        this.clock = clock;
        this.board = board;
        this.keys = KeptKeys.inMemory(project, clock);
    }

    @Override
    public KeptKeys keys() {
        return keys;
    }

    @Override
    public CommandOutcome submit(final CommandGroup group) {
        return kept(group, written(group, direct::submit));
    }

    @Override
    public CommandOutcome queue(final CommandGroup group) {
        final CommandOutcome outcome = written(group, direct::submit);
        if (outcome instanceof CommandOutcome.Refused refused
                && refused.cause() instanceof Error error) {
            // Goes on to the caller as a planner that dies: what it left due is settled at the next
            // start, never taken here for a refusal.
            throw error;
        }
        return kept(group, outcome);
    }

    @Override
    public boolean ends(final String group) {
        return direct.ends(group);
    }

    @Override
    public EndedSaves ended() {
        return saves;
    }

    /**
     * Writes a group and numbers it with the states it moved its items from and to; of a run's
     * group only the moves the planner makes by a work rule are told, as its run tells the others.
     */
    private CommandOutcome written(
            final CommandGroup group, final Function<CommandGroup, CommandOutcome> write) {
        final Set<String> items = new HashSet<>();
        group.commands().forEach(command -> items.addAll(StatesBefore.gives(command).keySet()));
        writing.lock();
        try {
            final boolean told = !group.settles() || !group.rules().isEmpty();
            final Map<String, Map<String, String>> before =
                    told && !items.isEmpty()
                            ? StatesBefore.each(held(), group.commands())
                            : Map.of();
            synchronized (ended) {
                open = Set.copyOf(items);
            }
            final CommandOutcome outcome = steps.written(group.id(), () -> write.apply(group));
            final List<Command> stand =
                    switch (outcome) {
                        case CommandOutcome.Done _ -> group.commands();
                        case CommandOutcome.Refused refused -> refused.done();
                        case CommandOutcome.Held held -> held.done();
                    };
            if (told && !stand.isEmpty()) {
                number(group, before, stand, created(outcome));
            }
            return outcome;
        } finally {
            synchronized (ended) {
                open = Set.of();
            }
            writing.unlock();
        }
    }

    private void number(
            final CommandGroup group,
            final Map<String, Map<String, String>> before,
            final List<Command> stand,
            final Map<String, CommandOutcome.Created> created) {
        final Map<String, String> from = new HashMap<>();
        final Map<String, String> to = new HashMap<>();
        final Map<String, String> made = new HashMap<>();
        for (final Command command : stand) {
            final CommandOutcome.@Nullable Created one = created.get(command.id());
            if (command instanceof Command.CreateIssue create && one != null) {
                final @Nullable String story = create.issue().story();
                if (story != null) {
                    made.put(one.item(), story);
                }
            }
            final Map<String, String> gives = StatesBefore.gives(command);
            before.getOrDefault(command.id(), Map.of())
                    .forEach(
                            (item, state) -> {
                                if (group.settles() && !group.rules().containsKey(item)) {
                                    return;
                                }
                                from.putIfAbsent(item, state);
                                to.put(item, Objects.requireNonNull(gives.get(item)));
                            });
        }
        final Map<String, String> rules = new HashMap<>(group.rules());
        rules.keySet().retainAll(to.keySet());
        synchronized (ended) {
            newest++;
            numbered.addLast(
                    new EndedSave(
                            newest,
                            group.id(),
                            group.caller(),
                            clock.instant(),
                            from,
                            to,
                            made,
                            rules));
            while (numbered.size() > MOST_KEPT) {
                numbered.removeFirst();
            }
        }
    }

    /** What each create that stands made, by its command's id. */
    private static Map<String, CommandOutcome.Created> created(final CommandOutcome outcome) {
        return switch (outcome) {
            case CommandOutcome.Done done -> done.created();
            case CommandOutcome.Refused refused -> refused.created();
            case CommandOutcome.Held held -> held.created();
        };
    }

    /** The board the store holds, or null when it cannot answer; the write goes on either way. */
    private @Nullable Board held() {
        try {
            return board.get();
        } catch (final RuntimeException unread) {
            LOG.warn(
                    "The board before a save of project {} could not be read, so where its items"
                            + " came from is told by nobody: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(unread.getMessage())));
            return null;
        }
    }

    /** Keeps how a group ended, so its state is read by its id and by its caller's key. */
    private CommandOutcome kept(final CommandGroup group, final CommandOutcome outcome) {
        final List<String> items = targets(group.commands());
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
                                    items,
                                    true);
                    case CommandOutcome.Refused refused ->
                            new Ended(
                                    null,
                                    refused.cause() instanceof RuntimeException cause
                                            ? SaveFailure.of(cause)
                                            : new SaveFailure("SaveFailed", "", List.of()),
                                    refused.done().isEmpty() ? items : targets(refused.done()),
                                    !refused.done().isEmpty());
                    case CommandOutcome.Held held ->
                            new Ended(
                                    null,
                                    new SaveFailure("SaveHeld", held.why(), List.of()),
                                    items,
                                    !held.done().isEmpty());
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

    /** The items the commands write, each once, in their order. */
    private static List<String> targets(final List<Command> commands) {
        return commands.stream().map(Rebasing::target).distinct().toList();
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
                        each,
                        !each.isEmpty()));
        return true;
    }

    @Override
    public Basis seenBy(final String window, final Basis seen, final Board board) {
        return direct.seenBy(window, seen, board);
    }

    @Override
    public CommandOutcome submitUnread(final CommandGroup group) {
        return kept(group, written(group, direct::submitUnread));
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
            return why == null
                    ? Optional.empty()
                    : Optional.of(Stopped.onCall(why, end.items(), end.stands()));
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
}
