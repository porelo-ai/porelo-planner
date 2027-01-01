package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.Rules;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.Workers;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Rebasing;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * Writes the existing issues of one board change: one command group per issue and one per story the
 * issues join or raise, each story written once. The store reads the call's items once before and
 * once after. What the call wrote and did not read again yet is laid over the board the next item
 * is judged on.
 */
final class BoardChangeWrites {

    /**
     * What an issue is to get, each member null when it is not to change.
     *
     * @param issue the issue's id
     * @param text its title and parts
     * @param fields its size, estimate and priority
     * @param worker who works it
     * @param blockers the ids of what blocks it
     */
    record Item(
            String issue,
            @Nullable TextEdit text,
            @Nullable Fields fields,
            @Nullable Worker worker,
            @Nullable List<String> blockers) {

        /** Whether a worker is named that the board's issue does not have. */
        boolean newWorker(final Board board) {
            return worker != null
                    && board.issue(issue).map(held -> held.worker() != worker).orElse(true);
        }

        /** Whether blockers are named that differ from those of the board's issue. */
        boolean newBlockers(final Board board) {
            return blockers != null
                    && board.issue(issue)
                            .map(held -> !held.blockedBy().equals(blockers))
                            .orElse(true);
        }

        /** Whether a part is to change that the call's one read judges; a text has its own. */
        boolean readOnce(final Board board) {
            return fields != null || newWorker(board) || newBlockers(board);
        }
    }

    /**
     * A story an issue joins or raises, as judged for that issue.
     *
     * @param index the item's place in the call
     * @param issue the issue
     */
    record Joining(int index, String issue) {}

    /** Takes what became of an item's parts. */
    interface Progress {

        /**
         * Notes a part of the item that stands.
         *
         * @param step the part's name
         */
        void stands(String step);

        /**
         * Notes a story the item raises.
         *
         * @param story the story's id
         */
        void raises(String story);

        /**
         * Notes that the item's group stopped after a write that stands but may not last.
         *
         * @param unsure what that write saved, in words
         * @param left what of the group was not saved, in words
         */
        void stopped(List<String> unsure, List<String> left);
    }

    private final String project;
    private final BoardProjects.Given given;
    private final PlanningStore store;
    private final CommandQueue queue;
    private final PlanningStore.Reads reads;
    private final boolean confirm;

    /** The ids the call's items are read by, less those it wrote. */
    private final Set<String> unwritten;

    private final Set<String> written = new LinkedHashSet<>();
    private final Map<String, Fields> fields = new LinkedHashMap<>();
    private final Map<String, List<String>> blockers = new LinkedHashMap<>();
    private final Map<String, String> raised = new LinkedHashMap<>();

    /** The priority the call wrote of each story, never written again over what came after it. */
    private final Map<String, String> raisedTo = new LinkedHashMap<>();

    BoardChangeWrites(
            final String project,
            final BoardProjects.Given given,
            final CommandQueue queue,
            final PlanningStore.Reads reads,
            final Set<String> targets,
            final boolean confirm) {
        this.project = project;
        this.given = given;
        this.store = given.store();
        this.queue = queue;
        this.reads = reads;
        this.unwritten = new LinkedHashSet<>(targets);
        this.confirm = confirm;
    }

    /** The ids of every item the call wrote. */
    Set<String> written() {
        return written;
    }

    /** Reads what the call wrote once, or answers null when that read fails. */
    @Nullable Board readAfter() {
        return written.isEmpty() ? store.board() : queue.readAfter(Set.copyOf(written));
    }

    /**
     * The ids a call's items are judged by: the issues, the stories they are in or join and the
     * blockers they get, with what those lead to.
     */
    static Set<String> targets(
            final Board board, final List<Item> items, final Map<String, List<Joining>> joining) {
        final Set<String> ids = new LinkedHashSet<>();
        final List<String> open = new ArrayList<>();
        for (final Item item : items) {
            if (item.readOnce(board)) {
                ids.add(item.issue());
            }
            final Fields set = item.fields();
            if (set != null && set.named().contains(Fields.Field.PRIORITY)
                    || item.newWorker(board)) {
                ids.addAll(StoryRules.holding(board, Set.of(item.issue())));
            }
            final List<String> by = item.blockers();
            if (by != null && item.newBlockers(board)) {
                open.addAll(by);
            }
        }
        joining.forEach(
                (story, issues) -> {
                    ids.add(story);
                    issues.forEach(
                            join -> {
                                ids.add(join.issue());
                                ids.addAll(StoryRules.holding(board, Set.of(join.issue())));
                            });
                });
        final Set<String> seen = new LinkedHashSet<>();
        while (!open.isEmpty()) {
            final String id = open.removeLast();
            if (seen.add(id)) {
                board.issue(id).ifPresent(issue -> open.addAll(issue.blockedBy()));
            }
        }
        ids.addAll(seen);
        return ids;
    }

    /**
     * Writes an issue's text, fields, the stories these raise, worker and blockers as one group. A
     * part that is refused is refused as alone: the parts before it are written first.
     */
    void write(final Item item, final Progress progress) {
        // A text that a story's write follows would else be seen there as a person's change.
        if (item.readOnce(board()) || item.text() != null && unwritten.contains(item.issue())) {
            reads.read(Set.copyOf(unwritten));
        }
        given.saves()
                .inTurn(
                        board -> names(board, item),
                        turn -> {
                            final Supplier<Boolean> save =
                                    () -> {
                                        final List<Step> steps = new ArrayList<>();
                                        final String group = UUID.randomUUID().toString();
                                        final Set<String> open = asked(item);
                                        final RuntimeException refusal =
                                                judge(group, item, steps, open);
                                        if (!steps.isEmpty()) {
                                            submit(group, item, steps, open, progress);
                                        }
                                        if (refusal != null) {
                                            throw refusal;
                                        }
                                        return Boolean.TRUE;
                                    };
                            return turn.free(save);
                        });
    }

    /** What an item's parts may write, the stories its priority may raise included. */
    private static SaveOrder.Names names(final Board board, final Item item) {
        final List<SaveOrder.Names> parts = new ArrayList<>();
        parts.add(SaveNames.items(board, Set.of(item.issue())));
        final Fields set = item.fields();
        if (set != null) {
            parts.add(SaveNames.fields(board, item.issue(), set));
        }
        final List<String> by = item.blockers();
        if (by != null) {
            parts.add(SaveNames.blockers(board, item.issue(), by));
        }
        return SaveNames.all(parts);
    }

    /** What a story's list with the issues that join it writes. */
    private static SaveOrder.Names joined(
            final Board board, final String story, final List<Joining> joining) {
        final Set<String> list =
                new LinkedHashSet<>(board.story(story).map(Story::issues).orElse(List.of()));
        joining.forEach(each -> list.add(each.issue()));
        return SaveNames.storyIssues(board, story, List.copyOf(list));
    }

    /** The names of the parts an item asks to change, in the order they are written. */
    private Set<String> asked(final Item item) {
        final Board board = board();
        final Set<String> parts = new LinkedHashSet<>();
        if (item.text() != null) {
            parts.add("text");
        }
        if (item.fields() != null) {
            parts.add("fields");
        }
        if (item.newWorker(board)) {
            parts.add("worker");
        }
        if (item.newBlockers(board)) {
            parts.add("blockers");
        }
        return parts;
    }

    /**
     * What a part of an item writes, as a person is told it.
     *
     * @param item the item
     * @param part the part's name, as {@link Progress#stands} names it
     * @return the words
     */
    static List<String> words(final Item item, final String part) {
        final TextEdit text = item.text();
        final Fields set = item.fields();
        final List<String> words = new ArrayList<>();
        if (part.equals("text") && text != null) {
            if (text.title() != null) {
                words.add("the title");
            }
            if (!text.written().isEmpty() || !text.removed().isEmpty()) {
                words.add("the text");
            }
        } else if (part.equals("fields") && set != null) {
            for (final Fields.Field field : Fields.Field.values()) {
                if (set.named().contains(field)) {
                    words.add("the " + field.name().toLowerCase(java.util.Locale.ROOT));
                }
            }
        } else {
            words.add("the " + part);
        }
        return words;
    }

    private static List<String> words(final Item item, final List<Step> steps) {
        return steps.stream()
                .flatMap(
                        step ->
                                step.raised().isEmpty()
                                        ? words(item, step.name()).stream()
                                        : raises(step.command()))
                .toList();
    }

    private static java.util.stream.Stream<String> raises(final Command command) {
        return command instanceof Command.Write write
                ? write.writes().priorities().keySet().stream().map(id -> "the priority of " + id)
                : java.util.stream.Stream.of();
    }

    /** One part of an item's group. */
    private record Step(String name, Command command) {

        /** The stories the part raises, none for a part of the issue itself. */
        Map<String, String> raised() {
            return command instanceof Command.Write write ? write.writes().priorities() : Map.of();
        }
    }

    /**
     * Judges the parts in order into the commands, up to the one refused, and answers that; the
     * parts judged are taken out of those open.
     */
    private @Nullable RuntimeException judge(
            final String group, final Item item, final List<Step> steps, final Set<String> open) {
        final String issue = item.issue();
        final Fields set = item.fields();
        try {
            if (set != null) {
                // Before the text, so a field the tracker lacks leaves nothing half saved.
                Edits.fields(board(), issue, set);
            }
            final TextEdit text = item.text();
            if (text != null) {
                final Board board = board();
                final TextEdit checked = Edits.text(board, issue, text);
                BoardTextChecks.judge(BoardTextChecks.edit(board, issue, checked), confirm);
                if (store.textChanges(issue, checked)) {
                    steps.add(
                            new Step(
                                    "text",
                                    new Command.SetText(
                                            id(group, steps),
                                            issue,
                                            checked,
                                            Basis.of(board),
                                            Recheck.none())));
                }
            }
            open.remove("text");
            if (set != null) {
                readRaised(Edits.raisedByFields(board(), issue, set).keySet());
                final Board board = board();
                final Map<String, String> raises = Edits.raisedByFields(board, issue, set);
                steps.add(
                        new Step(
                                "fields",
                                new Command.SetFields(
                                        id(group, steps),
                                        issue,
                                        set,
                                        Basis.of(board),
                                        Recheck.none())));
                // In the issue's own group, so one cut off here is resumed.
                raises.forEach(
                        (story, priority) ->
                                steps.add(
                                        new Step(
                                                "raise",
                                                raising(
                                                        id(group, steps),
                                                        board,
                                                        story,
                                                        priority))));
            }
            open.remove("fields");
            final Worker worker = item.worker();
            if (worker != null) {
                given.saves()
                        .free(
                                () -> {
                                    final Board board = board();
                                    final Writes writes = Workers.check(board, issue, worker);
                                    if (!writes.none()) {
                                        final var one =
                                                CommandGroups.of(
                                                                writes,
                                                                Basis.of(board),
                                                                Rules.workerRecheck(issue, worker),
                                                                board)
                                                        .commands();
                                        final Command.Write write = (Command.Write) one.getFirst();
                                        steps.add(
                                                new Step(
                                                        "worker",
                                                        new Command.Write(
                                                                id(group, steps),
                                                                write.target(),
                                                                write.writes(),
                                                                write.basis(),
                                                                write.recheck())));
                                    }
                                    return Boolean.TRUE;
                                });
            }
            open.remove("worker");
            final List<String> ids = item.blockers();
            if (ids != null) {
                final Board board = board();
                if (Edits.blockedBy(board, issue, ids)) {
                    steps.add(
                            new Step(
                                    "blockers",
                                    new Command.SetBlockers(
                                            id(group, steps),
                                            issue,
                                            ids,
                                            Basis.of(board),
                                            new Recheck(
                                                    Set.of(Recheck.Need.BLOCKERS),
                                                    Set.of(issue),
                                                    found -> Rules.blockedBy(found, issue, ids)))));
                }
            }
            open.remove("blockers");
            return null;
        } catch (final RuntimeException refused) {
            return refused;
        }
    }

    /** Reads the stories the call raised already again, so it is not refused for its own raise. */
    private void readRaised(final Set<String> stories) {
        final Set<String> again = new LinkedHashSet<>(stories);
        again.retainAll(raisedTo.keySet());
        if (!again.isEmpty()) {
            queue.readAfter(Set.copyOf(again));
        }
    }

    private static Command raising(
            final String id, final Board board, final String story, final String priority) {
        final var version = Basis.of(board).of(story);
        if (version == null) {
            throw new StoreException.NoSuchIssue(story);
        }
        return new Command.Write(
                id,
                story,
                new Writes(Map.of(), Map.of(), Map.of(), Map.of(story, priority)),
                new Basis(Map.of(story, version)),
                Recheck.none());
    }

    private static String id(final String group, final List<Step> steps) {
        return group + "/" + steps.size();
    }

    private void submit(
            final String group,
            final Item item,
            final List<Step> steps,
            final Set<String> open,
            final Progress progress) {
        final CommandOutcome outcome =
                queue.submitUnread(
                        new CommandGroup(group, steps.stream().map(Step::command).toList()));
        final int stand = done(outcome, steps.size());
        final int written = written(outcome, steps.size());
        for (final Step step : steps.subList(0, written)) {
            note(step.command());
            if (step.raised().isEmpty() && steps.indexOf(step) < stand) {
                progress.stands(step.name());
            }
            if (step.command() instanceof Command.SetFields set) {
                fields.put(item.issue(), set.fields());
            } else if (step.command() instanceof Command.SetBlockers set) {
                blockers.put(item.issue(), set.blockedBy());
            }
            step.raised()
                    .forEach(
                            (story, priority) -> {
                                raise(story, priority);
                                raisedTo.put(story, priority);
                                progress.raises(story);
                            });
        }
        if (written > stand) {
            final List<String> left =
                    new ArrayList<>(words(item, steps.subList(written, steps.size())));
            open.forEach(part -> left.addAll(words(item, part)));
            progress.stopped(words(item, steps.subList(stand, written)), left);
        }
        if (stand < steps.size()) {
            throw refusal(outcome, steps.get(stand).command());
        }
    }

    private void raise(final String story, final String priority) {
        raised.merge(
                story,
                priority,
                (one, two) ->
                        StoryRules.rank(one).orElse(Integer.MAX_VALUE)
                                        <= StoryRules.rank(two).orElse(Integer.MAX_VALUE)
                                ? one
                                : two);
    }

    private static int done(final CommandOutcome outcome, final int all) {
        return switch (outcome) {
            case CommandOutcome.Done _ -> all;
            case CommandOutcome.Refused refused -> refused.done().size();
            case CommandOutcome.Held held -> held.done().size();
        };
    }

    /** How many commands stand, those of a save that stands but may not last among them. */
    private static int written(final CommandOutcome outcome, final int all) {
        return CommandGroups.whole(outcome) != null
                        && outcome instanceof CommandOutcome.Refused refused
                ? all - refused.unsent().size()
                : done(outcome, all);
    }

    /** The refusal of the first part not written, as that part alone is refused. */
    private RuntimeException refusal(final CommandOutcome outcome, final Command command) {
        if (!(outcome instanceof CommandOutcome.Refused refused)) {
            return new StoreException.Busy(
                    store.board().repositories().isEmpty()
                            ? ""
                            : store.board().repositories().getFirst().name(),
                    outcome instanceof CommandOutcome.Held held ? held.until() : null);
        }
        final Throwable cause = refused.cause();
        if (cause instanceof TextEdit.Refused text) {
            return Edits.refused(text, "");
        }
        if (cause instanceof UnsupportedOperationException
                && command instanceof Command.Write w
                && !w.writes().workers().isEmpty()) {
            return WorkRefusal.notOffered(project, "This planner does not save workers.");
        }
        return CommandGroups.rethrown(cause);
    }

    private void note(final Command command) {
        final String target = Rebasing.target(command);
        written.add(target);
        unwritten.remove(target);
    }

    /**
     * What a story's one write came to.
     *
     * @param refused the items left out, each with why
     * @param joined the items this write put into the story, standing even when the rest failed
     * @param raising those of them that stand above the story until it is raised
     * @param failed the refusal that the items of the rest share, or null when the story stands
     * @param unsure what of the write stands but may not last, in words
     * @param left what of it was not saved after that, in words
     */
    record StoryWritten(
            Map<Integer, RuntimeException> refused,
            Set<Integer> joined,
            Set<Integer> raising,
            @Nullable RuntimeException failed,
            List<String> unsure,
            List<String> left) {

        private StoryWritten(
                final Map<Integer, RuntimeException> refused,
                final Set<Integer> joined,
                final Set<Integer> raising,
                final @Nullable RuntimeException failed) {
            this(refused, joined, raising, failed, List.of(), List.of());
        }

        private static StoryWritten failed(final @Nullable RuntimeException failed) {
            return new StoryWritten(Map.of(), Set.of(), Set.of(), failed);
        }
    }

    /** One try of a story's write. */
    private record Tried(StoryWritten written, @Nullable Throwable again) {}

    /**
     * Writes a story once: the issues that join it and the priority they raise it to. An issue that
     * may not join is left out and the others go on: a try that wrote nothing is made again without
     * the issues its refusal names, and not at all when it names none. Each try takes the project's
     * turn among the saves for itself.
     *
     * @param story the story's id
     * @param joining the issues that join it, in the call's order
     * @param raises what an issue raises as it joins, told by its place in the call
     * @param late the refusal of an issue that may not start any more, or null; asked before each
     *     try but the first
     */
    StoryWritten writeStory(
            final String story,
            final List<Joining> joining,
            final java.util.function.BiConsumer<Integer, String> raises,
            final Function<Joining, @Nullable RuntimeException> late) {
        final Map<Integer, RuntimeException> refused = new LinkedHashMap<>();
        List<Joining> rest = joining;
        while (true) {
            final List<Joining> trying = rest;
            final Tried tried;
            try {
                reads.read(Set.copyOf(unwritten));
                tried =
                        given.saves()
                                .inTurn(
                                        board -> joined(board, story, trying),
                                        turn ->
                                                turn.free(
                                                        () ->
                                                                storyWritten(
                                                                        story, trying, raises,
                                                                        refused)));
            } catch (final RuntimeException failure) {
                // A turn not had or a queue that drains refuses the items, never the whole call.
                return new StoryWritten(refused, Set.of(), Set.of(), failure);
            }
            final Throwable why = tried.again();
            if (why == null) {
                final StoryWritten one = tried.written();
                return new StoryWritten(
                        refused,
                        one.joined(),
                        one.raising(),
                        one.failed(),
                        one.unsure(),
                        one.left());
            }
            rest = rest.stream().filter(each -> !refused.containsKey(each.index())).toList();
            final Set<String> named = named(why, story);
            final List<Joining> out =
                    rest.stream().filter(each -> named.contains(each.issue())).toList();
            final List<Joining> left = out.isEmpty() ? rest : out;
            final RuntimeException shared =
                    java.util.Objects.requireNonNull(tried.written().failed());
            left.forEach(each -> refused.put(each.index(), shared));
            final List<Joining> on = new ArrayList<>();
            for (final Joining each : rest) {
                final RuntimeException spent = late.apply(each);
                if (refused.containsKey(each.index())) {
                    continue;
                }
                if (spent == null) {
                    on.add(each);
                } else {
                    refused.put(each.index(), spent);
                }
            }
            rest = on;
            if (rest.isEmpty()) {
                return new StoryWritten(refused, Set.of(), Set.of(), null);
            }
        }
    }

    /** The issues a refusal names, and those that stand in a story it names. */
    private Set<String> named(final Throwable why, final String story) {
        final Set<String> ids = new LinkedHashSet<>();
        if (why instanceof StoreException.Changed changed) {
            ids.addAll(changed.ids());
        } else if (why instanceof StoreException.NotSavable not && !not.issue().isEmpty()) {
            ids.add(not.issue());
        }
        final Set<String> named = new LinkedHashSet<>(ids);
        for (final String id : ids) {
            if (!id.equals(story)) {
                store.board().story(id).ifPresent(holder -> named.addAll(holder.issues()));
            }
        }
        return named;
    }

    private Tried storyWritten(
            final String story,
            final List<Joining> joining,
            final java.util.function.BiConsumer<Integer, String> raises,
            final Map<Integer, RuntimeException> refused) {
        readRaised(Set.of(story));
        final Board held = store.board();
        // The priorities the members have now, the story's own still as the store has it.
        final Map<String, String> before = new LinkedHashMap<>(raised);
        raised.keySet().removeIf(id -> !id.equals(story));
        Board board = board();
        final List<String> list =
                new ArrayList<>(held.story(story).map(Story::issues).orElse(List.of()));
        final List<String> had = List.copyOf(list);
        final List<Joining> joined = new ArrayList<>();
        final Set<Integer> above = new LinkedHashSet<>();
        final Map<Integer, Set<String>> raisedBy = new LinkedHashMap<>();
        for (final Joining each : joining) {
            if (list.contains(each.issue())) {
                // Another call put it there meanwhile, so nothing of it is written.
                continue;
            }
            final List<String> with = new ArrayList<>(list);
            with.add(each.issue());
            final Board judged = board;
            try {
                final Map<String, String> more =
                        given.saves()
                                .storyIssues(
                                        story,
                                        with,
                                        ignored -> Edits.storyIssues(judged, story, with),
                                        ignored -> Edits.raisedByStoryIssues(judged, story, with));
                more.forEach(this::raise);
                raisedBy.put(each.index(), more.keySet());
                // Judged without what other items raise by it: a story two issues raise fails both.
                final List<String> alone = new ArrayList<>(had);
                alone.add(each.issue());
                if (Edits.raisedByStoryIssues(board(raisedTo), story, alone).containsKey(story)) {
                    above.add(each.index());
                }
                list.add(each.issue());
                joined.add(each);
                board = withIssues(board(), story, list);
            } catch (final RuntimeException refusal) {
                refused.put(each.index(), refusal);
            }
        }
        final String group = UUID.randomUUID().toString();
        final List<Command> commands = new ArrayList<>();
        final boolean grows = !list.equals(had);
        if (grows) {
            commands.add(
                    new Command.SetStoryIssues(
                            group + "/0", story, list, Basis.of(held), Recheck.none()));
        }
        final Map<String, String> now = new LinkedHashMap<>(raised);
        raised.forEach(
                (id, priority) -> {
                    final var version = Basis.of(held).of(id);
                    if (version != null
                            && !priority.equals(raisedTo.get(id))
                            && held.story(id)
                                    .map(s -> !priority.equals(s.priority()))
                                    .orElse(false)) {
                        commands.add(
                                new Command.Write(
                                        group + "/" + commands.size(),
                                        id,
                                        new Writes(
                                                Map.of(), Map.of(), Map.of(), Map.of(id, priority)),
                                        new Basis(Map.of(id, version)),
                                        Recheck.none()));
                    }
                });
        raised.clear();
        raised.putAll(before);
        if (commands.isEmpty()) {
            return new Tried(StoryWritten.failed(null), null);
        }
        final CommandOutcome outcome = queue.submitUnread(new CommandGroup(group, commands));
        final int stand = done(outcome, commands.size());
        final int wrote = written(outcome, commands.size());
        for (final Command command : commands.subList(0, wrote)) {
            note(command);
            if (command instanceof Command.Write write) {
                raisedTo.putAll(write.writes().priorities());
            }
        }
        if (wrote > 0 && grows) {
            for (final Joining each : joined) {
                // The story it came from lost it by the same write.
                final Set<String> changed = new LinkedHashSet<>(Set.of(each.issue()));
                BoardIndex.of(held).stories(each.issue()).forEach(one -> changed.add(one.id()));
                written.addAll(changed);
                unwritten.removeAll(changed);
            }
        }
        final Set<Integer> in = new LinkedHashSet<>();
        if (stand > 0 && grows) {
            joined.forEach(each -> in.add(each.index()));
        }
        if (stand == commands.size()) {
            raised.putAll(now);
            raisedBy.forEach((index, stories) -> stories.forEach(id -> raises.accept(index, id)));
            return new Tried(new StoryWritten(Map.of(), in, above, null), null);
        }
        final RuntimeException failure = refusal(outcome, commands.get(stand));
        if (joined.size() > 1
                && stand == 0
                && outcome instanceof CommandOutcome.Refused failed
                && !failed.mayHaveWritten()
                && (failed.cause() instanceof StoreException.NotSavable
                        || failed.cause() instanceof StoreException.Changed changed
                                && !changed.ids().contains(story))) {
            // Made again without the issues that are why; a story that changed is why for all, and
            // any other refusal may pass, so its group stays to be sent again.
            queue.forget(group);
            return new Tried(StoryWritten.failed(failure), failed.cause());
        }
        return new Tried(
                new StoryWritten(
                        Map.of(),
                        in,
                        above,
                        failure,
                        wrote > stand ? storyWords(commands.subList(stand, wrote)) : List.of(),
                        wrote > stand
                                ? storyWords(commands.subList(wrote, commands.size()))
                                : List.of()),
                null);
    }

    private static List<String> storyWords(final List<Command> commands) {
        return commands.stream()
                .flatMap(
                        command ->
                                command instanceof Command.SetStoryIssues
                                        ? java.util.stream.Stream.of("the story")
                                        : raises(command))
                .toList();
    }

    /** The board the store holds with what this call wrote laid over it. */
    private Board board() {
        return board(raised);
    }

    private Board board(final Map<String, String> raised) {
        final Board held = store.board();
        if (fields.isEmpty() && blockers.isEmpty() && raised.isEmpty()) {
            return held;
        }
        return with(
                held,
                story -> {
                    final String priority = raised.get(story.id());
                    return priority == null ? story : story.withPriority(priority);
                },
                issue -> {
                    final Fields set = fields.get(issue.id());
                    final List<String> now = blockers.get(issue.id());
                    Issue laid = issue;
                    if (set != null
                            && set.named().contains(Fields.Field.PRIORITY)
                            && set.priority() != null) {
                        laid = laid.withPriority(set.priority());
                    }
                    return now == null ? laid : blocked(laid, now);
                });
    }

    private static Board withIssues(
            final Board board, final String story, final List<String> issues) {
        final Set<String> moved = new LinkedHashSet<>(issues);
        return with(
                board,
                each -> {
                    if (each.id().equals(story)) {
                        return withIssues(each, issues);
                    }
                    return each.issues().stream().anyMatch(moved::contains)
                            ? withIssues(
                                    each,
                                    each.issues().stream()
                                            .filter(id -> !moved.contains(id))
                                            .toList())
                            : each;
                },
                Function.identity());
    }

    private static Board with(
            final Board board,
            final Function<Story, Story> story,
            final Function<Issue, Issue> issue) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories().stream().map(story).toList(),
                board.issues().stream().map(issue).toList(),
                board.repositories(),
                board.faults(),
                board.tracked(),
                board.unlisted(),
                board.repositoryWarnings(),
                board.takes());
    }

    private static Story withIssues(final Story story, final List<String> issues) {
        return new Story(
                story.id(),
                story.title(),
                story.state(),
                story.priority(),
                story.size(),
                issues,
                story.description(),
                story.link(),
                story.issuesWhole(),
                story.closedAt(),
                story.warnings(),
                story.version(),
                story.labels(),
                story.created(),
                story.names());
    }

    private static Issue blocked(final Issue issue, final List<String> by) {
        return new Issue(
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.size(),
                by,
                issue.parent(),
                issue.link(),
                issue.text(),
                issue.worker(),
                issue.risk(),
                issue.estimate(),
                issue.minutes(),
                issue.tokens(),
                issue.priority(),
                issue.warnings(),
                issue.waitsOn(),
                issue.version(),
                issue.labels(),
                issue.stateSince(),
                issue.created(),
                issue.plan(),
                issue.names());
    }
}
