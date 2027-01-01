package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.core.FreedBlockers;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.AttachmentLinks;
import org.jspecify.annotations.Nullable;

/**
 * A save of the window split into commands, one per item it writes, and the answer to what became
 * of them.
 */
final class CommandGroups {

    private CommandGroups() {}

    /**
     * Splits a save into one command per item: the issues first, the stories after them, each with
     * its own part of the writes and the version the caller saw of it alone. The first command
     * carries the save's recheck, so the read set is judged once, before the first write; each
     * later one is held by its own version.
     *
     * @param writes what the save writes
     * @param seen the versions the caller saw, by item id
     * @param recheck the rules checked again before the first write
     * @param board the board the save was judged on, whose blocked-by links a blocker's building
     *     end removes in the same group
     * @return the group
     */
    static CommandGroup of(
            final Writes writes, final Basis seen, final Recheck recheck, final Board board) {
        return of(UUID.randomUUID().toString(), writes, seen, recheck, board);
    }

    /** As {@link #of(Writes, Basis, Recheck, Board)}, under an id the caller keeps. */
    static CommandGroup of(
            final String group,
            final Writes writes,
            final Basis seen,
            final Recheck recheck,
            final Board board) {
        final Set<String> targets = new LinkedHashSet<>();
        targets.addAll(writes.issues().keySet());
        targets.addAll(writes.workers().keySet());
        targets.addAll(writes.issueReasons().keySet());
        targets.addAll(writes.stories().keySet());
        targets.addAll(writes.priorities().keySet());
        targets.addAll(writes.storyReasons().keySet());
        targets.addAll(writes.plans().keySet());
        final List<Command> commands = new ArrayList<>();
        for (final String target : targets) {
            final Writes own =
                    new Writes(
                            only(writes.issues(), target),
                            only(writes.stories(), target),
                            only(writes.workers(), target),
                            only(writes.priorities(), target),
                            only(writes.issueReasons(), target),
                            only(writes.storyReasons(), target),
                            Map.of(),
                            only(writes.plans(), target));
            final Version version = seen.of(target);
            commands.add(
                    new Command.Write(
                            group + "/" + commands.size(),
                            target,
                            own,
                            version == null ? Basis.none() : new Basis(Map.of(target, version)),
                            commands.isEmpty() ? recheck : Recheck.none()));
        }
        commands.addAll(FreedBlockers.of(board, writes, group, commands.size()));
        return new CommandGroup(group, commands).needing(needs(commands, board));
    }

    /**
     * What each command of a save cannot stand without: an item's later command its earlier one, a
     * story's the writes of the issues it holds, and the removal of a blocker the move that ended
     * it. Any other two commands stand on their own, so one the tracker refuses ends alone.
     */
    private static Map<String, List<String>> needs(
            final List<Command> commands, final Board board) {
        final Map<String, List<String>> needs = new LinkedHashMap<>();
        for (int at = 0; at < commands.size(); at++) {
            final Command command = commands.get(at);
            final Set<String> on = new LinkedHashSet<>(List.of(target(command)));
            if (command instanceof Command.SetBlockers set) {
                board.issue(set.issue()).ifPresent(issue -> on.addAll(issue.blockedBy()));
                on.removeAll(set.blockedBy());
            } else {
                board.story(target(command)).ifPresent(story -> on.addAll(story.issues()));
            }
            needs.put(
                    command.id(),
                    commands.subList(0, at).stream()
                            .filter(before -> on.contains(target(before)))
                            .map(Command::id)
                            .toList());
        }
        return needs;
    }

    /**
     * Answers the board after a group, or throws what refused it: a refusal before any command was
     * written as the store gave it, so the answer is the one a single save gives; a refusal after
     * one was written as {@link StoreException.PartlySaved}; a group held unsent as busy.
     *
     * @param outcome what became of the group
     * @param store the project's store, read for the board a written group does not answer and for
     *     the repositories a refusal names
     * @return the board after the group
     */
    static Board saved(final CommandOutcome outcome, final PlanningStore store) {
        final @Nullable Board board = done(outcome, store).board();
        return board != null ? board : store.board();
    }

    /**
     * Answers a group written whole, or throws what refused it as {@link #saved} does.
     *
     * @param outcome what became of the group
     * @param store the project's store, read for the repositories a refusal names
     * @return the group written whole
     */
    static CommandOutcome.Done done(final CommandOutcome outcome, final PlanningStore store) {
        return switch (outcome) {
            case CommandOutcome.Done done -> done;
            case CommandOutcome.Refused refused -> {
                final StoreException.@Nullable PartlySaved whole = whole(outcome);
                if (whole != null) {
                    throw stopped(refused, whole, store);
                }
                if (refused.done().isEmpty()) {
                    throw rethrown(refused.cause());
                }
                throw partly(
                        refused.done(),
                        refused.refused(),
                        refused.cause().getMessage(),
                        store.board(),
                        refused.cause(),
                        false);
            }
            case CommandOutcome.Held held -> {
                final Board board = store.board();
                if (held.done().isEmpty()) {
                    // A save the tracker limited names when the planner sends it itself.
                    throw new StoreException.Busy(own(board), held.until());
                }
                // Part of it stands: never told as a plain wait, so it is not made again.
                throw partly(
                        held.done(),
                        held.unsent().isEmpty() ? null : held.unsent().getFirst(),
                        held.why(),
                        board,
                        null,
                        held.until() != null);
            }
        };
    }

    /**
     * The failure of a group whose refused command stands and only may not last, as {@link
     * StoreException.PartlySaved#whole()} tells it.
     *
     * @param outcome what became of the group
     * @return that failure, or null for any other outcome
     */
    static StoreException.@Nullable PartlySaved whole(final CommandOutcome outcome) {
        return outcome instanceof CommandOutcome.Refused refused
                        && refused.cause() instanceof StoreException.PartlySaved partly
                        && partly.whole()
                ? partly
                : null;
    }

    /**
     * The cause a refused group is told by; one that stopped after a command that stands but may
     * not last names what was not saved too.
     *
     * @param refused what became of the group
     * @param store the project's store, read for the repositories a refusal names
     * @return the cause
     */
    static Throwable told(final CommandOutcome.Refused refused, final PlanningStore store) {
        final StoreException.@Nullable PartlySaved whole = whole(refused);
        return whole == null ? refused.cause() : stopped(refused, whole, store);
    }

    /**
     * The failure told of a group that stopped after a command that stands but may not last: that
     * failure itself when nothing was left to write, else one that names what was not saved too.
     */
    private static StoreException.PartlySaved stopped(
            final CommandOutcome.Refused refused,
            final StoreException.PartlySaved whole,
            final PlanningStore store) {
        if (refused.unsent().isEmpty()) {
            return whole;
        }
        final Board board = store.board();
        final Set<String> issues = new LinkedHashSet<>();
        final Set<String> pushed = new LinkedHashSet<>();
        final Set<String> saved = new LinkedHashSet<>();
        for (final Command command : refused.done()) {
            final String target = target(command);
            saved.add(target);
            issues.add(target);
            pushed.add(repository(board, target));
        }
        saved.removeAll(whole.issues());
        issues.addAll(whole.issues());
        pushed.addAll(whole.pushed());
        final Set<String> left = new LinkedHashSet<>();
        for (final Command command : refused.unsent()) {
            final String target = target(command);
            left.add(
                    switch (command) {
                        case Command.SetBlockers _ -> target + "'s blocker links";
                        case Command.Write write when !write.writes().priorities().isEmpty() ->
                                target + "'s priority";
                        default -> notSaved(command, target, issues);
                    });
        }
        return StoreException.PartlySaved.stopped(
                repository(board, target(refused.unsent().getFirst())),
                List.copyOf(pushed),
                List.copyOf(issues),
                (saved.isEmpty() ? "" : String.join(", ", saved) + " saved; ") + whole.getMessage(),
                List.copyOf(left),
                whole);
    }

    /** The answer of a save that stands while the tracker did not write its story's state. */
    static StoreException.PartlySaved untold(final List<String> made) {
        return StoreException.PartlySaved.following(made, HeldSavesService.STORY_LEFT);
    }

    /**
     * What one command of the window wrote: the board after it when the queue answered one, and
     * what it made when it is a create. Nothing is read after the write here: a read that failed
     * then would answer a write that stands as failed, and the window's retry would write it again.
     *
     * @param board the board after it, or null when the queue answered none, as for a comment
     * @param created what a create made, or null for any other command
     * @param storyLeft whether the tracker did not write the state of the item's story
     */
    record Written(
            @Nullable Board board, CommandOutcome.@Nullable Created created, boolean storyLeft) {

        /**
         * Answers itself, or throws the sentence on a story's state the tracker did not write, for
         * a call answered with what it saved.
         *
         * @return what was written
         * @throws StoreException.PartlySaved when a story's state was not written
         */
        Written told() {
            if (storyLeft) {
                throw untold(created == null ? List.of() : List.of(created.item()));
            }
            return this;
        }

        /**
         * Answers the board after an edit judged on the versions the window saw, read now when the
         * queue answered none. A read that fails then answers an error although the edit stands;
         * the window's retry carries the same versions, which the edit moved, so it is refused as
         * changed and never written twice.
         *
         * @param store the project's store
         * @return the board after the edit
         */
        Board judged(final PlanningStore store) {
            return board != null ? board : store.board();
        }

        /**
         * Answers the board after a create, as the queue answered it or as the store holds it now.
         * A create's retry is judged on no version of what it makes, so a board that cannot be read
         * never answers as a failure that is tried again.
         *
         * @param store the project's store
         * @return the board after the create
         * @throws StoreException.PartlySaved when no board can be had: the item stands and the
         *     window reads the board again rather than sending the create again
         */
        Board afterCreate(final PlanningStore store) {
            if (board != null) {
                return board;
            }
            final CommandOutcome.Created stands = made();
            try {
                return store.board();
            } catch (final RuntimeException unread) {
                final StoreException.PartlySaved partly =
                        new StoreException.PartlySaved(
                                "",
                                List.of(),
                                stands.item()
                                        + " was added, and the board after it could not be read;"
                                        + " read the board again.");
                partly.initCause(unread);
                throw partly;
            }
        }

        /**
         * Answers what the create made.
         *
         * @return what it made
         * @throws StoreException.PartlySaved when the create stood and the tracker named nothing it
         *     made, which the batch contract allows: the caller reads the board again rather than
         *     making it twice, as an internal error would lead it to
         */
        CommandOutcome.Created made() {
            if (created == null) {
                throw new StoreException.PartlySaved(
                        "",
                        List.of(),
                        "The item was added, and the tracker did not name it; read the board"
                                + " again.");
            }
            return created;
        }
    }

    /**
     * Hands one command to a queue as a group of its own and answers what it wrote, or throws what
     * refused it, as the store gave it.
     *
     * @param queue the project's queue
     * @param store the project's store
     * @param command makes the command from the id it is given
     * @return the board the queue answered after it, never read here, and what it made
     */
    static Written one(
            final CommandQueue queue,
            final PlanningStore store,
            final java.util.function.Function<String, Command> command) {
        return one(queue, store, command, Map.of(), Basis.none());
    }

    /**
     * Hands one command to a queue with the priorities of the stories it raises, in the same group,
     * so the edit and the raise are one save.
     *
     * @param queue the project's queue
     * @param store the project's store
     * @param command makes the command from the id it is given
     * @param raised each story raised, with its new priority, written after the command
     * @param board the versions the stories raised are judged on; none for a story the command
     *     writes
     * @return the board the queue answered after the group, and what the command made
     */
    static Written one(
            final CommandQueue queue,
            final PlanningStore store,
            final java.util.function.Function<String, Command> command,
            final Map<String, String> raised,
            final Basis board) {
        return one(queue, store, command, raised, board, made -> {});
    }

    /**
     * As {@link #one(CommandQueue, PlanningStore, java.util.function.Function, Map, Basis)},
     * telling what the command made before a raise that was not written is thrown.
     *
     * @param queue the project's queue
     * @param store the project's store
     * @param command makes the command from the id it is given
     * @param raised each story raised, with its new priority, written after the command
     * @param board the versions the stories raised are judged on
     * @param told takes what the command made, when it made something
     * @return the board the queue answered after the group, and what the command made
     */
    static Written one(
            final CommandQueue queue,
            final PlanningStore store,
            final java.util.function.Function<String, Command> command,
            final Map<String, String> raised,
            final Basis board,
            final java.util.function.Consumer<CommandOutcome.Created> told) {
        return one(UUID.randomUUID().toString(), queue, store, command, raised, board, told);
    }

    /** As the one above, under an id the caller keeps, by which the queue knows the group. */
    static Written one(
            final String group,
            final CommandQueue queue,
            final PlanningStore store,
            final java.util.function.Function<String, Command> command,
            final Map<String, String> raised,
            final Basis board,
            final java.util.function.Consumer<CommandOutcome.Created> told) {
        final Command made = command.apply(group + "/0");
        final List<Command> commands = new ArrayList<>(List.of(made));
        raised.forEach(
                (story, priority) -> {
                    final Version version = board.of(story);
                    if (version == null) {
                        // The story is gone from the board the edit was judged on.
                        throw new StoreException.NoSuchIssue(story);
                    }
                    commands.add(
                            new Command.Write(
                                    group + "/" + commands.size(),
                                    story,
                                    new Writes(
                                            Map.of(), Map.of(), Map.of(), Map.of(story, priority)),
                                    new Basis(Map.of(story, version)),
                                    Recheck.none()));
                });
        final CommandOutcome outcome = queue.submit(new CommandGroup(group, commands));
        if (made instanceof Command.CreateIssue
                && outcome instanceof CommandOutcome.Refused refused
                && refused.done().isEmpty()
                && !refused.mayHaveWritten()) {
            // The caller is told and makes the issue again: kept, it would be made twice.
            queue.forget(group);
        }
        final Map<String, CommandOutcome.Created> created =
                switch (outcome) {
                    case CommandOutcome.Done done -> done.created();
                    case CommandOutcome.Refused refused -> refused.created();
                    case CommandOutcome.Held held -> held.created();
                };
        if (created.get(made.id()) instanceof CommandOutcome.Created one) {
            told.accept(one);
        }
        if (created.containsKey(made.id()) && goesOn(outcome, made)) {
            // The item stands and its caller is told so; what is missing of it is sent by the
            // planner itself, or held for the person.
            return new Written(null, created.get(made.id()), false);
        }
        final CommandOutcome.Done done = done(outcome, store);
        return new Written(done.board(), done.created().get(made.id()), done.storyLeft());
    }

    /**
     * Whether a group whose create made its item, and which is not written whole, needs nothing
     * more of its caller: the planner sends the rest itself, or the create alone stopped part way
     * after the item was made. A refusal of another command, as a story's raise, is the caller's.
     */
    private static boolean goesOn(final CommandOutcome outcome, final Command made) {
        return switch (outcome) {
            case CommandOutcome.Done _ -> false;
            case CommandOutcome.Held held -> held.until() != null;
            case CommandOutcome.Refused refused -> refused.refused().id().equals(made.id());
        };
    }

    /**
     * The cause as it was thrown when it is unchecked, an {@link Error} too; any other kept as the
     * cause of an unchecked one.
     */
    static RuntimeException rethrown(final Throwable cause) {
        if (cause instanceof RuntimeException unchecked) {
            return unchecked;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(cause.getMessage(), cause);
    }

    /**
     * The answer for a group written in part: the repositories that hold what was written, each
     * item that stands once, with the state it was moved to, and the repository not written. An
     * item one of whose commands stood is named saved once, and what of it the refused command
     * would have written is named not saved, or not saved yet when the planner sends it itself.
     */
    private static StoreException.PartlySaved partly(
            final List<Command> done,
            final @Nullable Command refused,
            final @Nullable String why,
            final Board board,
            final @Nullable Throwable cause,
            final boolean waits) {
        final String failed = refused == null ? "" : target(refused);
        final Set<String> pushed = new LinkedHashSet<>();
        final Map<String, String> stand = new LinkedHashMap<>();
        for (final Command command : done) {
            final String target = target(command);
            pushed.add(repository(board, target));
            final String named = stands(command, target);
            // A later command of the same item, such as its freed blockers, keeps its state.
            stand.merge(target, named, (first, later) -> first.equals(target) ? later : first);
        }
        final StoreException.PartlySaved partly =
                new StoreException.PartlySaved(
                        repository(board, failed),
                        List.copyOf(pushed),
                        List.copyOf(stand.values()),
                        String.join(", ", stand.keySet())
                                + " saved; "
                                + notSaved(refused, failed, stand.keySet())
                                + (waits ? " not saved yet: " : " not saved: ")
                                + why);
        if (cause != null) {
            partly.initCause(cause);
        }
        return partly;
    }

    /**
     * What the refused command would have written: its item when none of the item's commands stood,
     * else the part of the item it would have written, so a part left unwritten is never hidden
     * behind the item's saved name.
     */
    private static String notSaved(
            final @Nullable Command refused, final String failed, final Set<String> saved) {
        if (refused == null) {
            return "the rest";
        }
        if (!saved.contains(failed)) {
            return failed;
        }
        return switch (refused) {
            case Command.SetBlockers _ -> failed + "'s blocker links";
            case Command.SetFields _ -> failed + "'s fields";
            case Command.SetStoryIssues _ -> failed + "'s issue list";
            case Command.SetText set -> {
                final AttachmentEdit attachment = set.edit().attachment();
                yield attachment == null
                        ? failed + "'s text"
                        : failed + "'s attachment " + AttachmentLinks.name(attachment);
            }
            default -> "the rest of " + failed;
        };
    }

    /** An issue moved by a window's write as {@code id=state}; any other command by its id. */
    private static String stands(final Command command, final String target) {
        if (command instanceof Command.Write write) {
            final String state =
                    write.writes()
                            .issues()
                            .getOrDefault(target, write.writes().stories().get(target));
            if (state != null) {
                return target + "=" + state;
            }
        }
        return target;
    }

    /** The items whose own write is among the commands given, as their state and its reason are. */
    static Set<String> written(final List<Command> done) {
        final Set<String> items = new LinkedHashSet<>();
        for (final Command command : done) {
            if (command instanceof Command.Write write) {
                items.add(write.target());
            }
        }
        return items;
    }

    private static String target(final Command command) {
        return switch (command) {
            case Command.Write write -> write.target();
            case Command.SetBlockers set -> set.issue();
            case Command.SetFields set -> set.issue();
            case Command.SetStoryIssues set -> set.story();
            case Command.SetText set -> set.item();
            case Command.SaveResult save -> save.issue();
            case Command.AddFigures add -> add.issue();
            default -> command.id();
        };
    }

    /** The repository an item stands in: an issue's own, a story's the project's own. */
    private static String repository(final Board board, final String id) {
        return board.issue(id).map(Issue::repository).orElseGet(() -> own(board));
    }

    private static String own(final Board board) {
        return board.repositories().isEmpty() ? "" : board.repositories().getFirst().name();
    }

    private static <T> Map<String, T> only(final Map<String, T> map, final String id) {
        final Map<String, T> one = new LinkedHashMap<>();
        final T value = map.get(id);
        if (value != null) {
            one.put(id, value);
        }
        return one;
    }
}
