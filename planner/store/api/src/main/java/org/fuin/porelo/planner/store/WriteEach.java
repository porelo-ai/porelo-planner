package org.fuin.porelo.planner.store;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A group's write made with a store's calls for one command or for several: consecutive window
 * writes, or settings of blockers, each on an item of its own, go in one call, any other command
 * alone. A command is put on the version an earlier write of the same write answered for its item.
 * A conflict stops only the commands that depend on its item; a failure stops every command after
 * it, since what it left is not known.
 */
final class WriteEach {

    /** A command's rule is running, so a failure now is its refusal. */
    private static final int RULE_RUNNING = 1;

    /** A command's rule passed, so a failure now may follow a write. */
    private static final int RULE_PASSED = 2;

    private final PlanningStore store;

    private final List<Command> commands;

    private final @Nullable CommandWritten[] answered;

    /** The versions the writes so far answered and the store confirmed, by item. */
    private final Map<String, Version> left = new HashMap<>();

    /** The items a command did not stand on, which a later command depending on them leaves. */
    private final Set<String> stopped = new HashSet<>();

    private WriteEach(final PlanningStore store, final List<Command> commands) {
        this.store = store;
        this.commands = List.copyOf(commands);
        this.answered = new CommandWritten[this.commands.size()];
    }

    /**
     * Writes the commands with the store's calls, each answered on its own.
     *
     * @param store the store
     * @param commands the commands, in order
     * @return what became of each
     * @throws Error as a store's call threw it, which leaves what stands unknown
     */
    static GroupWritten write(final PlanningStore store, final List<Command> commands) {
        return new WriteEach(store, commands).write();
    }

    private GroupWritten write() {
        boolean halted = false;
        int index = 0;
        while (index < commands.size()) {
            final Command command = commands.get(index);
            if (halted || dependsOnStopped(command)) {
                answered[index] = new CommandWritten.NotSent(command.id());
                stop(command);
                index++;
                continue;
            }
            final int end = together(index);
            final List<Command> sent = new ArrayList<>();
            for (final Command each : commands.subList(index, end)) {
                sent.add(Rebasing.of(each, left));
            }
            final WrittenTogether result = checked(call(sent), sent.size());
            int at = index;
            for (final Written each : result.written()) {
                final Command written = commands.get(at);
                final String target = Rebasing.target(written);
                switch (each) {
                    case Written.Done done -> {
                        answered[at] = new CommandWritten.Done(written.id(), done.created());
                        final @Nullable Version version = Rebasing.left(done.board(), target);
                        // A version that may carry another writer's change is no ground for a
                        // later write.
                        if (version == null || !store.showsWriteAlone(target, version)) {
                            left.remove(target);
                        } else {
                            left.put(target, version);
                        }
                    }
                    case Written.Conflict conflict -> {
                        answered[at] = new CommandWritten.Conflict(written.id(), conflict.places());
                        stop(written);
                    }
                }
                at++;
            }
            final @Nullable RuntimeException failed = result.failed();
            if (failed != null) {
                final boolean may =
                        result.sent() > 0 && !StoreException.refusedBeforeWriting(failed);
                final int reached = Math.min(end, may ? at + result.sent() : at + 1);
                for (int each = at; each < reached; each++) {
                    final String id = commands.get(each).id();
                    answered[each] =
                            may
                                    ? new CommandWritten.Unknown(id, failed)
                                    : new CommandWritten.Failed(id, failed);
                }
                halted = true;
                index = reached;
            } else {
                // A conflict ended the call early: the commands after it are taken again.
                index = at;
            }
        }
        final List<CommandWritten> all = new ArrayList<>();
        for (final CommandWritten each : answered) {
            all.add(java.util.Objects.requireNonNull(each));
        }
        return new GroupWritten(all, null);
    }

    /** A command that did not stand: those after it on its item are not sent. */
    private void stop(final Command command) {
        final String target = Rebasing.target(command);
        if (!target.isEmpty()) {
            stopped.add(target);
        }
    }

    /**
     * A call's answer as far as it concerns the commands sent: one that answered none of them and
     * names no failure, or more than were sent, leaves what stands unknown.
     */
    private static WrittenTogether checked(final WrittenTogether result, final int sent) {
        if (result.written().size() > sent
                || (result.written().isEmpty() && result.failed() == null)) {
            return new WrittenTogether(
                    List.of(),
                    new IllegalStateException("The store's call answered no command it was sent."),
                    sent);
        }
        final List<Written> written = result.written();
        if (result.failed() == null
                && written.size() < sent
                && !(written.getLast() instanceof Written.Conflict)) {
            // Neither a conflict nor a failure ended the answer early, so the commands left
            // unanswered were sent and may stand.
            return new WrittenTogether(
                    written,
                    new IllegalStateException(
                            "The store's call answered "
                                    + written.size()
                                    + " of the "
                                    + sent
                                    + " commands it was sent."),
                    sent - written.size());
        }
        return result;
    }

    /**
     * Whether a command reads or writes an item a command before it did not stand on: the same
     * item, an item its rule starts from, or any item at all for a rule that reads beyond its own
     * items, which the store alone knows.
     */
    private boolean dependsOnStopped(final Command command) {
        if (stopped.isEmpty()) {
            return false;
        }
        final Recheck recheck = command.recheck();
        return stopped.contains(Rebasing.target(command))
                || !recheck.needs().isEmpty()
                || recheck.from().stream().anyMatch(stopped::contains);
    }

    /**
     * The end of the commands written in one call from the index given: one command, or consecutive
     * window writes, or settings of blockers, each on an item of its own and none depending on an
     * item stopped.
     */
    private int together(final int index) {
        int end = index + 1;
        final Class<? extends Command> kind = commands.get(index).getClass();
        if (kind != Command.Write.class && kind != Command.SetBlockers.class) {
            return end;
        }
        final Set<String> items = new HashSet<>();
        items.add(Rebasing.target(commands.get(index)));
        while (end < commands.size()
                && commands.get(end).getClass() == kind
                && !dependsOnStopped(commands.get(end))
                && items.add(Rebasing.target(commands.get(end)))) {
            end++;
        }
        return end;
    }

    /**
     * One call of the store for the commands given: a window's writes and settings of blockers with
     * the store's own call for several, any other command alone, its failure answered as the
     * failure of that one command.
     */
    private WrittenTogether call(final List<Command> sent) {
        if (sent.getFirst() instanceof Command.SetBlockers) {
            return store.blockTogether(sent.stream().map(Command.SetBlockers.class::cast).toList());
        }
        if (sent.size() == 1 && !(sent.getFirst() instanceof Command.Write)) {
            final int[] ruled = new int[1];
            try {
                return WrittenTogether.answered(
                        List.of(store.writeAlone(ruled(sent.getFirst(), ruled))));
            } catch (final RuntimeException failed) {
                // A failure that is no store's, thrown while the rule ran, is the rule's own
                // refusal: given before anything was written.
                final boolean refusedByRule =
                        ruled[0] == RULE_RUNNING && !(failed instanceof StoreException);
                return new WrittenTogether(List.of(), failed, refusedByRule ? 0 : 1);
            }
        }
        return store.writeTogether(sent.stream().map(Command.Write.class::cast).toList());
    }

    /**
     * The command with its recheck's rule noting when it runs and when it passed, so a failure
     * while it ran is known as the rule's refusal; a command of another kind as it is.
     */
    private static Command ruled(final Command command, final int[] ruled) {
        final Recheck rules = command.recheck();
        final Recheck told =
                new Recheck(
                        rules.needs(),
                        rules.from(),
                        found -> {
                            ruled[0] = RULE_RUNNING;
                            rules.rule().accept(found);
                            ruled[0] = RULE_PASSED;
                        });
        return switch (command) {
            case Command.SetFields set ->
                    new Command.SetFields(set.id(), set.issue(), set.fields(), set.basis(), told);
            case Command.SetText set ->
                    new Command.SetText(set.id(), set.item(), set.edit(), set.basis(), told);
            case Command.SetStoryIssues set ->
                    new Command.SetStoryIssues(
                            set.id(), set.story(), set.issues(), set.basis(), told);
            case Command.SaveResult save ->
                    new Command.SaveResult(
                            save.id(),
                            save.issue(),
                            save.result(),
                            save.stage(),
                            save.basis(),
                            told,
                            save.stood());
            case Command.CreateIssue create ->
                    new Command.CreateIssue(
                            create.id(), create.issue(), create.basis(), told, create.since());
            case Command.CreateIdea create ->
                    new Command.CreateIdea(
                            create.id(), create.idea(), create.basis(), told, create.since());
            case Command.CreateStory create ->
                    new Command.CreateStory(
                            create.id(), create.story(), create.basis(), told, create.since());
            case Command.AddUnlisted add ->
                    new Command.AddUnlisted(add.id(), add.issue(), add.basis(), told);
            case Command.CorrectLabels correct ->
                    new Command.CorrectLabels(
                            correct.id(), correct.repository(), correct.calls(), told);
            default -> command;
        };
    }
}
