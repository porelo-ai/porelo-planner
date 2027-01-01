package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.contracts.planner.BatchSaved;
import org.fuin.porelo.contracts.planner.ChangedItem;
import org.fuin.porelo.contracts.planner.ItemResult;
import org.fuin.porelo.contracts.planner.TrackerProblem;
import org.fuin.porelo.planner.core.BoardChanges;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.MoveIssues;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.PreAnalysis;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Applies a board change of new and changed issues in one call, a whole use case. Every item is
 * judged on what needs no write before anything is written; then each is written through the
 * board's own use cases in {@link BoardService}, so each is judged by their rules in its turn among
 * the saves, and a refused item never stops the others, a failure of the store included. The
 * windows are told once the call ends. It knows no HTTP; an item's refusal is answered through
 * {@link BoardService.ItemProblems}.
 */
@Service
public class BoardChangeService {

    private final BoardProjects projects;

    private final ChangesRegistry changes;

    private final BoardService edits;

    private final BoardService.ItemProblems problems;

    private final CallBudget budget;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param edits the board's use cases that add an issue and edit its text, fields, worker,
     *     blockers, story and state
     * @param problems answers a refused item as its call alone would
     * @param budget the time a change may spend before it starts no further item
     */
    public BoardChangeService(
            final BoardProjects projects,
            final ChangesRegistry changes,
            final BoardService edits,
            final BoardService.ItemProblems problems,
            final CallBudget budget) {
        this.projects = projects;
        this.changes = changes;
        this.edits = edits;
        this.problems = problems;
        this.budget = budget;
    }

    /**
     * Applies a board change: the new issues first, each after the new issues it waits on and
     * otherwise in the order sent, then their blockers, then the changes of existing issues.
     *
     * <p>A task's item into a closed state is refused as PersonOnly before it is judged, and the
     * others go on. Once the call's time is spent no further item starts, and each item not started
     * is refused as CallTimeSpent; an item started goes on through all its steps.
     *
     * @param name the project's checked name
     * @param change reads the change, given the project's board for the ids it names
     * @param caller who asks: a task, or the window
     * @return the revision after the call and what became of each item, new issues first
     */
    public BatchSaved applyBoardChange(
            final String name,
            final Function<Supplier<Board>, BoardChangeRequests.Change> change,
            final Caller caller) {
        final CallBudget.Started started = budget.start();
        final BoardProjects.Given given = projects.given(name);
        final BoardChangeRequests.Change asked = change.apply(() -> given.store().board());
        try {
            return ScopedValue.where(CallBudget.CALL, started)
                    .call(() -> applied(name, given, asked, caller, started));
        } finally {
            changes.saved(name, given);
        }
    }

    /** The states an update's move passes on its way, none when it names none. */
    private static List<String> throughOf(final BoardChangeRequests.Update update) {
        final List<String> through = update.through();
        return through == null ? List.of() : through;
    }

    private BatchSaved applied(
            final String name,
            final BoardProjects.Given given,
            final BoardChangeRequests.Change change,
            final Caller caller,
            final CallBudget.Started started) {
        final PlanningStore store = given.store();
        final Board read = store.board();
        final Set<String> keys = new java.util.HashSet<>();
        change.creates().forEach(item -> keys.add(item.key()));
        final Call call = new Call(name, changed -> changedItems(store, changed), problems, read);

        final List<Outcome> creates = new ArrayList<>();
        final List<BoardChanges.Item> asked = new ArrayList<>();
        for (final BoardChangeRequests.NewItem item : change.creates()) {
            creates.add(new Outcome(call, null, item.key(), item.repository()));
            asked.add(
                    new BoardChanges.Item(
                            item.key(),
                            "",
                            restOf(item),
                            item.story(),
                            item.blockedBy(),
                            stateUnread(caller, item) ? null : madeIn(read, item, caller)));
        }
        final List<Outcome> updates = new ArrayList<>();
        for (final BoardChangeRequests.Update item : change.updates()) {
            final String repository =
                    read.issue(item.issue())
                            .map(org.fuin.porelo.planner.store.Issue::repository)
                            .orElse("");
            updates.add(new Outcome(call, item.issue(), null, repository));
            final @Nullable TextEdit parts = item.parts();
            asked.add(
                    new BoardChanges.Item(
                            null,
                            item.issue(),
                            item.title() == null && parts == null
                                    ? null
                                    : new TextEdit(
                                            TextEdit.Kind.ISSUE,
                                            item.title(),
                                            parts == null ? Map.of() : parts.written(),
                                            parts == null ? Set.of() : parts.removed()),
                            item.story(),
                            item.blockedBy(),
                            item.state()));
        }

        // Every item is judged on what needs no write before any is written.
        final List<Outcome> outcomes = new ArrayList<>(creates);
        outcomes.addAll(updates);
        // A task's item that names a state only the person sets is refused before it is judged, and
        // stays so refused.
        final java.util.@Nullable Set<String> readings =
                caller.principal() == null ? null : projects.readingStates(name);
        for (int at = 0; at < outcomes.size(); at++) {
            final BoardChanges.Item item = asked.get(at);
            final Refusal personOnly =
                    PersonOnly.of(
                            caller,
                            read,
                            readings,
                            at < creates.size() ? "" : item.issue(),
                            item.state(),
                            at < creates.size()
                                    ? List.of()
                                    : throughOf(change.updates().get(at - creates.size())));
            if (personOnly != null) {
                outcomes.get(at).fail(personOnly);
            }
        }
        BoardChanges.judge(read, asked)
                .forEach(
                        (at, refusal) -> {
                            if (!outcomes.get(at).refused()) {
                                outcomes.get(at).fail(refusal);
                            }
                        });
        // Each item's texts are judged against the board as read, so a dated line or an
        // unconfirmed line naming who asked refuses its item before anything is written; the
        // judge under the lock at each write settles a text another call changed since the read.
        for (int index = 0; index < creates.size(); index++) {
            final BoardChangeRequests.NewItem item = change.creates().get(index);
            creates.get(index)
                    .attempt(
                            () -> {
                                AssistantIssues.check(caller, read, item.repository());
                                BoardTextChecks.judge(
                                        BoardTextChecks.newIssue(item.title(), item.parts()),
                                        Boolean.TRUE.equals(change.confirm()));
                            });
        }
        for (int index = 0; index < updates.size(); index++) {
            final BoardChangeRequests.Update item = change.updates().get(index);
            final @Nullable TextEdit parts = item.parts();
            updates.get(index)
                    .attempt(
                            () ->
                                    BoardTextChecks.judge(
                                            BoardTextChecks.edit(
                                                    read,
                                                    item.issue(),
                                                    new TextEdit(
                                                            TextEdit.Kind.ISSUE,
                                                            item.title(),
                                                            parts == null
                                                                    ? Map.of()
                                                                    : parts.written(),
                                                            Set.of())),
                                            Boolean.TRUE.equals(change.confirm())));
        }
        for (int index = 0; index < creates.size(); index++) {
            final BoardChangeRequests.NewItem item = change.creates().get(index);
            final Outcome outcome = creates.get(index);
            outcome.attempt(
                    () -> {
                        outcome.story = target(read, keys, "", item.story());
                        outcome.blockers = targets(read, keys, "", item.blockedBy());
                    });
        }
        for (int index = 0; index < updates.size(); index++) {
            final BoardChangeRequests.Update item = change.updates().get(index);
            final Outcome outcome = updates.get(index);
            outcome.attempt(
                    () -> {
                        outcome.story = target(read, keys, item.issue(), item.story());
                        final List<String> blockers = item.blockedBy();
                        outcome.blockers =
                                blockers == null
                                        ? null
                                        : targets(read, keys, item.issue(), blockers);
                    });
        }

        final Map<String, String> made = new HashMap<>();
        final Set<String> refused = new java.util.HashSet<>();
        // Each new issue is made after the new issues it waits on, so one the store refuses at
        // its write leaves none of those that wait on it made; the answers keep the order sent.
        for (final int index : dependencyOrder(change.creates())) {
            final BoardChangeRequests.NewItem item = change.creates().get(index);
            final Outcome outcome = creates.get(index);
            notStarted(outcome, "", started);
            if (outcome.blockers != null && !outcome.blockers.isEmpty()) {
                outcome.later.add("the blockers");
            }
            outcome.attempt(
                    () -> {
                        refusedKeys(outcome.blockers, refused);
                        create(name, given, item, madeIn(read, item, caller), outcome);
                    });
            // One whose raise alone failed stands, so those it blocks are made.
            final String id = outcome.item;
            if (id != null) {
                made.put(item.key(), id);
            } else if (outcome.refused()) {
                refused.add(item.key());
            }
        }
        finished(name, given, change.creates(), creates, made);
        updates(
                name,
                given,
                change.updates(),
                updates,
                made,
                Boolean.TRUE.equals(change.confirm()),
                started);

        final List<ItemResult> results = new ArrayList<>();
        // An item no step of which wrote or answered has no version: the board read before any
        // write is not the board a lock judged, so none is taken from it.
        for (final Outcome outcome : outcomes) {
            results.add(outcome.result(call.versions));
        }
        return new BatchSaved(call.after.revision().value(), results, Map.copyOf(call.versions));
    }

    /**
     * Refuses an item not refused yet as CallTimeSpent once the call's time is spent, before any
     * step of it is written; an item started goes on through all its steps.
     */
    private void notStarted(
            final Outcome outcome, final String item, final CallBudget.Started started) {
        if (!outcome.refused() && started.spent()) {
            outcome.refuse(problems.refused(CallBudget.spent(item)));
        }
    }

    /** The parts of a new issue beside What must be true. */
    private static @Nullable TextEdit restOf(final BoardChangeRequests.NewItem item) {
        final Map<TextEdit.Part, String> rest = new LinkedHashMap<>(item.parts());
        rest.remove(TextEdit.Part.WHAT_MUST_BE_TRUE);
        if (rest.isEmpty()) {
            return null;
        }
        return new TextEdit(TextEdit.Kind.ISSUE, null, rest, EnumSet.noneOf(TextEdit.Part.class));
    }

    /** The items an ItemChanged refusal names, as the board holds them now, or gone. */
    private List<ChangedItem> changedItems(
            final PlanningStore store, final StoreException.Changed changed) {
        try {
            return BoardController.changed(store, changed.ids());
        } catch (final RuntimeException unreadable) {
            // The refusal stands; only the items it would show cannot be read now.
            return changed.ids().stream()
                    .map(id -> new ChangedItem(id, true, null, null, null))
                    .toList();
        }
    }

    /**
     * The state a new issue is made in, told once for the whole change: the first issue made under
     * a story in its pre-analysis ends that, and the others stand beside it all the same.
     */
    private static @Nullable String madeIn(
            final Board read, final BoardChangeRequests.NewItem item, final Caller caller) {
        return PreAnalysis.stateOfNew(
                read, item.story(), item.state(), caller.preAnalyzes(item.story(), item.state()));
    }

    /** Whether nobody can say who makes the item, whose own step then refuses it alone. */
    private static boolean stateUnread(
            final Caller caller, final BoardChangeRequests.NewItem item) {
        return caller.assistant() == Caller.Assistant.UNREAD
                && item.story() != null
                && item.state() == null;
    }

    /** Makes one new issue in its story and state with all its parts, in one save. */
    private void create(
            final String name,
            final BoardProjects.Given given,
            final BoardChangeRequests.NewItem item,
            final @Nullable String state,
            final Outcome outcome) {
        final PlanningStore store = given.store();
        final Map<TextEdit.Part, String> rest = new LinkedHashMap<>(item.parts());
        final String mustBeTrue = rest.remove(TextEdit.Part.WHAT_MUST_BE_TRUE);
        final org.fuin.porelo.planner.store.@Nullable Worker worker = item.worker();
        final @Nullable String story = storyOf(outcome.story, Map.of(), "");
        final Set<String> joined = story == null ? Set.of() : Set.of(story);
        final BoardService.AddedIssue added =
                outcome.guarded(
                        joined,
                        () ->
                                edits.addIssue(
                                        name,
                                        given,
                                        new TrackerRequests.IssueRequest(
                                                item.repository(),
                                                item.title(),
                                                mustBeTrue,
                                                item.size(),
                                                worker == null ? null : worker.name(),
                                                seen(store),
                                                null,
                                                item.priority(),
                                                story,
                                                state,
                                                false,
                                                List.of(),
                                                item.estimateMinutes()),
                                        // Its texts were judged with the body's confirm before
                                        // any item was written.
                                        true,
                                        rest,
                                        id -> outcome.item = id));
        outcome.item = added.id();
        added.raised().forEach(outcome::raises);
        final Set<String> targets = new java.util.HashSet<>(joined);
        targets.add(added.id());
        outcome.call.saved(added.board(), added.versions(), targets);
        outcome.stands("the new issue");
    }

    /** Writes the blockers of the new issues in one save. */
    private void finished(
            final String name,
            final BoardProjects.Given given,
            final List<BoardChangeRequests.NewItem> items,
            final List<Outcome> outcomes,
            final Map<String, String> made) {
        final BoardChangeCreates writes =
                new BoardChangeCreates(
                        given,
                        edits.queue(name, given.store()),
                        new BoardChangeCreates.Progress() {
                            @Override
                            public void saved(
                                    final Board before,
                                    final Board board,
                                    final Set<String> targets) {
                                call(outcomes)
                                        .saved(
                                                board,
                                                WrittenVersions.of(
                                                        before, board, targets, Basis.of(before)),
                                                targets);
                            }

                            @Override
                            public void lost(final Set<String> targets) {
                                call(outcomes).lost(targets);
                            }

                            @Override
                            public void stands(final int index, final String step) {
                                outcomes.get(index).stands(step);
                            }

                            @Override
                            public void refused(final int index, final RuntimeException why) {
                                outcomes.get(index).refusedBy(why);
                            }
                        });
        final List<BoardChangeCreates.Blocked> blocked = new ArrayList<>();
        for (int index = 0; index < items.size(); index++) {
            final int at = index;
            final Outcome outcome = outcomes.get(at);
            final List<BoardChanges.Target> blockers = outcome.blockers;
            final String id = outcome.item;
            if (id != null && blockers != null && !blockers.isEmpty()) {
                // Refuses an item after a store that stopped the call.
                outcome.later.clear();
                outcome.attempt(
                        () ->
                                blocked.add(
                                        new BoardChangeCreates.Blocked(
                                                at, id, ids(blockers, made, id))));
            }
        }
        writes.block(blocked);
    }

    /**
     * Writes the existing issues: one group for each, one for each story they join, then their
     * states. The items are read once before the groups and once after them.
     */
    private void updates(
            final String name,
            final BoardProjects.Given given,
            final List<BoardChangeRequests.Update> items,
            final List<Outcome> outcomes,
            final Map<String, String> made,
            final boolean confirm,
            final CallBudget.Started started) {
        if (items.isEmpty()) {
            return;
        }
        final PlanningStore store = given.store();
        final Board before = store.board();
        final Map<Integer, BoardChangeWrites.Item> parts = new LinkedHashMap<>();
        final Map<String, List<BoardChangeWrites.Joining>> joining = new LinkedHashMap<>();
        for (int index = 0; index < items.size(); index++) {
            final int at = index;
            final Outcome outcome = outcomes.get(at);
            outcome.attempt(
                    () -> {
                        final BoardChangeRequests.Update item = items.get(at);
                        final String story = storyOf(outcome.story, made, item.issue());
                        final BoardChangeWrites.Item part = parts(before, item, outcome, made);
                        parts.put(at, part);
                        outcome.part = part;
                        if (story != null
                                && !before.story(story)
                                        .map(Story::issues)
                                        .orElse(List.of())
                                        .contains(item.issue())) {
                            joining.computeIfAbsent(story, s -> new ArrayList<>())
                                    .add(new BoardChangeWrites.Joining(at, item.issue()));
                            outcome.later.add("the story");
                        }
                        if (item.state() != null
                                && !item.state()
                                        .equals(
                                                before.issue(item.issue())
                                                        .map(Issue::state)
                                                        .orElse(null))) {
                            outcome.later.add("the state");
                        }
                    });
        }
        store.together(
                reads -> {
                    final BoardChangeWrites writes =
                            new BoardChangeWrites(
                                    name,
                                    given,
                                    edits.queue(name, store),
                                    reads,
                                    BoardChangeWrites.targets(
                                            before, List.copyOf(parts.values()), joining),
                                    confirm);
                    groups(items, outcomes, parts, joining, writes, started);
                    answered(name, before, items, outcomes, parts, joining, writes);
                    return null;
                });
        for (int index = 0; index < items.size(); index++) {
            final BoardChangeRequests.Update item = items.get(index);
            final Outcome outcome = outcomes.get(index);
            if (item.state() == null && outcome.stands.isEmpty()) {
                outcome.attempt(() -> store.force(List.of(item.issue())));
            }
            if (item.state() != null) {
                if (outcome.stands.isEmpty()) {
                    notStarted(outcome, item.issue(), started);
                }
                // A state a person set since the call read the issue is theirs, not moved over.
                final @Nullable String from =
                        before.issue(item.issue()).map(Issue::state).orElse(null);
                outcome.later.remove("the state");
                outcome.attempt(() -> move(name, given, item, from, outcome));
            }
        }
    }

    /** Writes each issue's group, then each story they join once. */
    private void groups(
            final List<BoardChangeRequests.Update> items,
            final List<Outcome> outcomes,
            final Map<Integer, BoardChangeWrites.Item> parts,
            final Map<String, List<BoardChangeWrites.Joining>> joining,
            final BoardChangeWrites writes,
            final CallBudget.Started started) {
        for (int index = 0; index < items.size(); index++) {
            final int at = index;
            final Outcome outcome = outcomes.get(at);
            notStarted(outcome, items.get(at).issue(), started);
            outcome.attempt(
                    () ->
                            writes.write(
                                    java.util.Objects.requireNonNull(parts.get(at)),
                                    new BoardChangeWrites.Progress() {
                                        @Override
                                        public void stands(final String step) {
                                            outcome.stands(step);
                                        }

                                        @Override
                                        public void raises(final String story) {
                                            outcome.raises(story);
                                        }

                                        @Override
                                        public void stopped(
                                                final List<String> unsure,
                                                final List<String> left) {
                                            outcome.stopped(unsure, left);
                                        }
                                    }));
        }
        for (final String story : joining.keySet()) {
            final List<BoardChangeWrites.Joining> joins =
                    joining.getOrDefault(story, List.of()).stream()
                            .filter(
                                    each -> {
                                        // Refuses an item after a store that stopped the call.
                                        final Outcome outcome = outcomes.get(each.index());
                                        outcome.attempt(() -> {});
                                        if (outcome.stands.isEmpty()) {
                                            notStarted(outcome, each.issue(), started);
                                        }
                                        return !outcomes.get(each.index()).refused();
                                    })
                            .toList();
            if (joins.isEmpty()) {
                continue;
            }
            final BoardChangeWrites.StoryWritten wrote =
                    writes.writeStory(
                            story,
                            joins,
                            (at, id) -> outcomes.get(at).raises(id),
                            each ->
                                    started.spent() && outcomes.get(each.index()).stands.isEmpty()
                                            ? CallBudget.spent(each.issue())
                                            : null);
            joins.forEach(each -> outcomes.get(each.index()).later.remove("the story"));
            wrote.joined().forEach(at -> outcomes.get(at).stands("story"));
            wrote.refused().forEach((at, refusal) -> outcomes.get(at).attempt(throwing(refusal)));
            final RuntimeException failed = wrote.failed();
            if (failed == null) {
                continue;
            }
            for (final BoardChangeWrites.Joining each : joins) {
                final int at = each.index();
                // One that joined needs the rest only for a raise.
                if (!wrote.refused().containsKey(at)
                        && (!wrote.joined().contains(at) || wrote.raising().contains(at))) {
                    outcomes.get(at).stopped(wrote.unsure(), wrote.left());
                    outcomes.get(at).refusedBy(failed);
                }
            }
        }
    }

    private static Call call(final List<Outcome> outcomes) {
        return outcomes.getFirst().call;
    }

    private static Runnable throwing(final RuntimeException refusal) {
        return () -> {
            throw refusal;
        };
    }

    /** Reads what was written once and answers each item's versions from that board. */
    private void answered(
            final String name,
            final Board before,
            final List<BoardChangeRequests.Update> items,
            final List<Outcome> outcomes,
            final Map<Integer, BoardChangeWrites.Item> parts,
            final Map<String, List<BoardChangeWrites.Joining>> joining,
            final BoardChangeWrites writes) {
        // Null when that read failed: every write stands, only the versions are unknown.
        final @Nullable Board after = writes.readAfter();
        for (int index = 0; index < items.size(); index++) {
            final Outcome outcome = outcomes.get(index);
            final String issue = items.get(index).issue();
            final Set<String> targets = new java.util.LinkedHashSet<>(outcome.raised);
            targets.add(issue);
            final int at = index;
            joining.forEach(
                    (story, joins) -> {
                        if (joins.stream().anyMatch(each -> each.index() == at)) {
                            targets.add(story);
                        }
                    });
            final BoardChangeWrites.Item part = parts.get(index);
            final boolean named =
                    part != null
                            && (part.text() != null
                                    || part.fields() != null
                                    || part.worker() != null
                                    || part.blockers() != null);
            if (outcome.refused() || after == null) {
                outcome.call.lost(targets);
            } else if (named || targets.size() > 1) {
                outcome.call.saved(
                        after,
                        WrittenVersions.of(before, after, targets, Basis.of(before)),
                        targets);
                for (final String step : outcome.stands) {
                    BoardSaves.logged(
                            "the " + step + " of issue", issue, name, after.revision().value());
                }
            }
        }
    }

    /** What of an update differs from the board held; a field equal to the issue's is not named. */
    private static BoardChangeWrites.Item parts(
            final Board board,
            final BoardChangeRequests.Update item,
            final Outcome outcome,
            final Map<String, String> made) {
        final String issue = item.issue();
        final org.fuin.porelo.planner.store.Issue held =
                board.issue(issue)
                        .orElseThrow(
                                () ->
                                        new Moves.Refused(
                                                "NoSuchIssue",
                                                "There is no issue " + issue + ".",
                                                Map.of("issue", issue)));
        final TextEdit parts = item.parts();
        final BoardChangeRequests.@Nullable Size asked = item.size();
        final BoardChangeRequests.@Nullable Size size =
                asked == null || java.util.Objects.equals(asked.value(), held.size())
                        ? null
                        : asked;
        final BoardChangeRequests.@Nullable Estimate estimate =
                unchanged(item.estimateMinutes(), held.estimate()) ? null : item.estimateMinutes();
        final @Nullable String priority =
                java.util.Objects.equals(item.priority(), held.priority()) ? null : item.priority();
        final Set<Fields.Field> named = EnumSet.noneOf(Fields.Field.class);
        if (size != null) {
            named.add(Fields.Field.SIZE);
        }
        if (estimate != null) {
            named.add(Fields.Field.ESTIMATE);
        }
        if (priority != null) {
            named.add(Fields.Field.PRIORITY);
        }
        final List<BoardChanges.Target> blockers = outcome.blockers;
        return new BoardChangeWrites.Item(
                issue,
                item.title() == null && parts == null
                        ? null
                        : new TextEdit(
                                TextEdit.Kind.ISSUE,
                                item.title(),
                                parts == null ? Map.of() : parts.written(),
                                parts == null ? Set.of() : parts.removed()),
                named.isEmpty()
                        ? null
                        : new Fields(
                                named,
                                size == null ? null : size.value(),
                                estimate == null ? null : estimate.minutes(),
                                priority,
                                null),
                item.worker(),
                blockers == null ? null : ids(blockers, made, issue));
    }

    /**
     * Moves one existing issue into its state, after its other changes stand, from the state the
     * call read it in.
     */
    private void move(
            final String name,
            final BoardProjects.Given given,
            final BoardChangeRequests.Update item,
            final @Nullable String from,
            final Outcome outcome) {
        final PlanningStore store = given.store();
        final String issue = item.issue();
        final String state = java.util.Objects.requireNonNull(item.state());
        final org.fuin.porelo.planner.store.Revision beforeMove = store.board().revision();
        final BoardService.SavedMoves batch =
                outcome.guarded(
                        Set.of(issue),
                        () ->
                                edits.moveMany(
                                        name,
                                        given,
                                        List.of(
                                                new MoveIssues.Ask(
                                                        issue,
                                                        state,
                                                        null,
                                                        item.through() == null
                                                                ? List.of()
                                                                : item.through(),
                                                        from)),
                                        // A stage failing after them names what of the
                                        // update stands already beside the stages.
                                        Map.of(issue, List.copyOf(outcome.stands))));
        final ItemResult moved = batch.answer().results().get(0);
        final @Nullable TrackerProblem refusal = moved.refusal();
        if (refusal != null) {
            // A move refused before any stage wrote nothing, so the version an earlier step
            // gave stands; one that wrote a stage left the issue and its stories changed.
            if (!beforeMove.equals(batch.board().revision())) {
                outcome.call.lost(Set.of(issue), batch.board());
            }
            outcome.refuse(refusal);
            return;
        }
        final Set<String> moves = new java.util.HashSet<>(batch.answer().versions().keySet());
        moves.add(issue);
        outcome.call.saved(batch.board(), batch.answer().versions(), moves);
        outcome.state = moved.state();
        if (ItemResult.OutcomeWords.SAVED.equals(moved.outcome())) {
            outcome.stands("state");
        }
    }

    /**
     * Whether an update's estimate is what the issue holds already, so naming it writes nothing.
     *
     * @param asked the estimate the update names, or null when it names none
     * @param held the issue's estimate in minutes, or null when it has none
     * @return true when the update names no estimate or the one the issue holds
     */
    private static boolean unchanged(
            final BoardChangeRequests.@Nullable Estimate asked, final @Nullable Double held) {
        if (asked == null) {
            return true;
        }
        final @Nullable Integer minutes = asked.minutes();
        return minutes == null ? held == null : held != null && held == minutes.doubleValue();
    }

    /**
     * The places of the new issues in the order they are made: each after the new issues its
     * blockers name by key, otherwise in the order sent. A story never names a new issue, so it
     * orders nothing; a circle of keys, which the judge refuses, is broken where it is met.
     *
     * @param creates the new issues in the order sent
     * @return their places, each once
     */
    private static List<Integer> dependencyOrder(final List<BoardChangeRequests.NewItem> creates) {
        final Map<String, Integer> places = new HashMap<>();
        for (int index = 0; index < creates.size(); index++) {
            places.putIfAbsent(creates.get(index).key(), index);
        }
        final List<Integer> order = new ArrayList<>();
        final Set<Integer> placed = new java.util.HashSet<>();
        for (int index = 0; index < creates.size(); index++) {
            place(index, creates, places, placed, order);
        }
        return order;
    }

    /** Places a new issue after the new issues it waits on, each once. */
    private static void place(
            final int index,
            final List<BoardChangeRequests.NewItem> creates,
            final Map<String, Integer> places,
            final Set<Integer> placed,
            final List<Integer> order) {
        if (!placed.add(index)) {
            return;
        }
        final List<String> blockers = creates.get(index).blockedBy();
        if (blockers != null) {
            for (final String blocker : blockers) {
                final Integer first = places.get(blocker);
                if (first != null) {
                    place(first, creates, places, placed, order);
                }
            }
        }
        order.add(index);
    }

    /** Refuses a new issue before it is made when a blocker's new issue was refused already. */
    private static void refusedKeys(
            final @Nullable List<BoardChanges.Target> blockers, final Set<String> refused) {
        if (blockers == null) {
            return;
        }
        for (final BoardChanges.Target blocker : blockers) {
            if (blocker instanceof BoardChanges.Key key && refused.contains(key.key())) {
                BoardChanges.id(blocker, Map.of(), "");
            }
        }
    }

    private static Basis seen(final PlanningStore store) {
        return Basis.of(store.board());
    }

    private static BoardChanges.@Nullable Target target(
            final Board read,
            final Set<String> keys,
            final String item,
            final @Nullable String ref) {
        return ref == null ? null : BoardChanges.target(read, keys, item, ref);
    }

    private static List<BoardChanges.Target> targets(
            final Board read, final Set<String> keys, final String item, final List<String> refs) {
        return refs.stream().map(ref -> BoardChanges.target(read, keys, item, ref)).toList();
    }

    private static List<String> ids(
            final List<BoardChanges.Target> targets,
            final Map<String, String> made,
            final String item) {
        return targets.stream().map(target -> BoardChanges.id(target, made, item)).toList();
    }

    /** A story is named by its id; a key names a new issue, which is no story. */
    private static @Nullable String storyOf(
            final BoardChanges.@Nullable Target target,
            final Map<String, String> made,
            final String item) {
        if (target == null) {
            return null;
        }
        if (target instanceof BoardChanges.Key) {
            throw Edits.refused(item, "story", "The story is no story of the project.");
        }
        return BoardChanges.id(target, made, item);
    }

    /** What one call of the change shares across its items. */
    private static final class Call {
        private final String project;
        private final Function<StoreException.Changed, List<ChangedItem>> items;
        private final BoardService.ItemProblems problems;
        private Board after;
        private final Map<String, String> versions = new java.util.TreeMap<>();

        /** The refusal of a store that cannot be reached or is busy, which the later items get. */
        private @Nullable TrackerProblem stopped;

        Call(
                final String project,
                final Function<StoreException.Changed, List<ChangedItem>> items,
                final BoardService.ItemProblems problems,
                final Board before) {
            this.project = project;
            this.items = items;
            this.problems = problems;
            this.after = before;
        }

        /**
         * Merges a completed step: the versions of its targets replace what earlier steps gave, and
         * no version of a story that holds or held a target stays, since the step changed it too.
         * The change names no versions seen, so a story is answered only when it is a target.
         */
        void saved(
                final Board board, final Map<String, String> written, final Set<String> targets) {
            forget(targets, board);
            written.forEach(
                    (id, version) -> {
                        if (targets.contains(id)) {
                            versions.put(id, version);
                        }
                    });
            after = board;
        }

        /**
         * Leaves out the versions of a step that threw, whatever it wrote before: of its targets
         * and of every story that holds one, and of any earlier step.
         */
        void lost(final Set<String> targets) {
            forget(targets, after);
        }

        /** Leaves out the versions of targets a step wrote, as seen on the board it left. */
        void lost(final Set<String> targets, final Board board) {
            forget(targets, board);
        }

        private void forget(final Set<String> targets, final Board board) {
            versions.keySet().removeAll(targets);
            versions.keySet().removeAll(WrittenVersions.holding(after, board, targets));
        }
    }

    /** What became of one item of the change. */
    private static final class Outcome {
        private final Call call;
        private @Nullable String item;
        private final @Nullable String key;
        private final String repository;
        private BoardChanges.@Nullable Target story;
        private @Nullable List<BoardChanges.Target> blockers;
        private final List<String> stands = new ArrayList<>();
        private final List<String> raised = new ArrayList<>();
        private @Nullable String state;
        private @Nullable TrackerProblem problem;

        /** The parts an update asks, or null before they are read and for a new issue. */
        private BoardChangeWrites.@Nullable Item part;

        /** What the steps after the one that runs still write, in words. */
        private final List<String> later = new ArrayList<>();

        /** What the step that stopped wrote without the disk confirming it, in words. */
        private List<String> unsure = List.of();

        /** What the step that stopped did not write, in words. */
        private List<String> left = List.of();

        Outcome(
                final Call call,
                final @Nullable String item,
                final @Nullable String key,
                final String repository) {
            this.call = call;
            this.item = item;
            this.key = key;
            this.repository = repository;
        }

        boolean refused() {
            return problem != null;
        }

        /** Notes a story the item raised. */
        void raises(final String story) {
            if (!raised.contains(story)) {
                raised.add(story);
            }
        }

        /** Refuses the item by a failure it shares with others, unless it is refused already. */
        void refusedBy(final RuntimeException failure) {
            if (problem == null) {
                fail(failure);
            }
        }

        /** Notes what the step that stopped wrote, perhaps not to last, and what it did not. */
        void stopped(final List<String> unsure, final List<String> left) {
            this.unsure = unsure;
            this.left = left;
        }

        /** Notes that a step of the item wrote. */
        void stands(final String step) {
            stands.add(step);
        }

        /**
         * Runs one call of a step and, when it throws, leaves its targets out of the versions: it
         * may have written some of them before it threw.
         */
        <T> T guarded(final Set<String> targets, final java.util.function.Supplier<T> step) {
            try {
                return step.get();
            } catch (final RuntimeException failure) {
                this.call.lost(targets);
                throw failure;
            }
        }

        /** Runs one step of the item, unless an earlier step refused it, keeping its refusal. */
        void attempt(final Runnable step) {
            if (problem != null) {
                return;
            }
            final @Nullable TrackerProblem stopped = call.stopped;
            if (stopped != null) {
                refuse(stopped);
                return;
            }
            try {
                step.run();
            } catch (final RuntimeException failure) {
                fail(failure);
            }
        }

        /**
         * Answers the item with the refusal a failure stands for; a failure that is none of the
         * planner's refusals is the call's own and goes on.
         */
        void fail(final RuntimeException failure) {
            if (failure instanceof StoreException.PartlySaved partly && partly.mayNotLast()) {
                problem = call.problems.failed(notLasting(partly), call.items);
                return;
            }
            final TrackerProblem answer;
            if (failure instanceof StoreException.NotSavable notSavable) {
                answer =
                        call.problems.refused(
                                Edits.refused(
                                        item == null ? "" : item,
                                        notSavable.field(),
                                        String.valueOf(notSavable.getMessage())));
            } else if (failure instanceof StoreException refusal) {
                answer = call.problems.failed(refusal, call.items);
                if (refusal instanceof StoreException.Unreachable
                        || refusal instanceof StoreException.Busy
                        || refusal instanceof StoreException.StaleRevision) {
                    // The items after it are not tried against a store that cannot answer.
                    call.stopped = answer;
                }
            } else if (failure instanceof UnsupportedOperationException) {
                answer =
                        call.problems.refused(
                                WorkRefusal.notOffered(
                                        call.project, "This planner does not offer this change."));
            } else {
                // A failure that is none of the planner's refusals is thrown on by the answer.
                answer = call.problems.refused(failure);
            }
            refuse(answer, false);
        }

        /**
         * The failure of a step that stands but may not last: itself when it was the last one, else
         * one that names what of the item is saved and what is not.
         */
        private StoreException.PartlySaved notLasting(final StoreException.PartlySaved partly) {
            if (left.isEmpty() && later.isEmpty()) {
                return partly;
            }
            final List<String> missing = new ArrayList<>(partly.left());
            missing.addAll(left);
            missing.addAll(later);
            final BoardChangeWrites.Item asked = part;
            if (item == null || asked == null || unsure.isEmpty()) {
                return StoreException.PartlySaved.stopped(
                        repository,
                        partly.pushed(),
                        partly.issues(),
                        partly.saved(),
                        missing,
                        partly);
            }
            final List<String> sure =
                    stands.stream()
                            .flatMap(step -> BoardChangeWrites.words(asked, step).stream())
                            .toList();
            return StoreException.PartlySaved.stopped(
                    repository,
                    List.of(repository),
                    List.of(item),
                    item
                            + ": "
                            + (sure.isEmpty()
                                    ? ""
                                    : String.join(", ", sure)
                                            + (sure.size() > 1 ? " are saved; " : " is saved; "))
                            + StoreException.PartlySaved.mayBeLost(unsure),
                    missing,
                    partly);
        }

        /**
         * Refuses the item; a changed issue some step of which wrote already is refused as
         * PartlySaved, never silently. A new issue that stands shows its id beside its refusal.
         */
        void refuse(final TrackerProblem refusal) {
            refuse(refusal, true);
        }

        /**
         * Refuses the item as {@link #refuse(TrackerProblem)} does; a refusal of a move through
         * stages that is PartlySaved names the steps of the item already, one of a step that failed
         * does not.
         */
        private void refuse(final TrackerProblem refusal, final boolean named) {
            problem =
                    stands.isEmpty()
                                    || key != null
                                    || named && "PartlySaved".equals(refusal.title())
                            ? refusal
                            : call.problems.partlySaved(
                                    item == null ? "" : item, repository, stands, refusal);
        }

        /** Answers the final version only for an item whose change was not refused. */
        ItemResult result(final Map<String, String> versions) {
            final @Nullable TrackerProblem refused = problem;
            if (refused != null) {
                return new ItemResult(
                        item, key, ItemResult.OutcomeWords.REFUSED, null, null, null, refused);
            }
            final String outcome =
                    stands.isEmpty()
                            ? ItemResult.OutcomeWords.UNCHANGED
                            : ItemResult.OutcomeWords.SAVED;
            final String id = item;
            final String version = id == null ? null : versions.get(id);
            return new ItemResult(
                    item, key, outcome, state, version, raised.isEmpty() ? null : raised, null);
        }
    }
}
