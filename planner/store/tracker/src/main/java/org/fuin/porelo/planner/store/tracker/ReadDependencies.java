package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.model.CloseReason;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.IssueSet;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Dependencies;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.PriorityOptions;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.jspecify.annotations.Nullable;

/**
 * The dependencies the rules read, from one read of issues with their related issues: the board the
 * store holds, with the items the read reached shown as the tracker holds them now and each story
 * placed again by its issues as they stand, and the links of an unlisted issue and the ranks of the
 * items read answered from the same read, so a rule costs the tracker nothing beyond it.
 */
final class ReadDependencies implements Dependencies {

    private final IssueSet read;

    private final Seen seen;

    private final Workflow workflow;

    private final Board board;

    private final StoryStates storyStates;

    private final PriorityOptions options;

    /**
     * Lays what a read found onto the board held.
     *
     * @param held the board the store holds
     * @param read the answer of the one read of the rules
     * @param seen what the window saw, which names each issue read by the planner's id
     * @param workflow the project's workflow, to name the state an item stands in
     * @param storyStates the project's rule that gives a story its state from its issues' states
     * @param options the tracker's options for the planner's priorities
     */
    ReadDependencies(
            final Board held,
            final IssueSet read,
            final Seen seen,
            final Workflow workflow,
            final StoryStates storyStates,
            final PriorityOptions options) {
        this.options = options;
        this.storyStates = storyStates;
        this.read = read;
        this.seen = seen;
        this.workflow = workflow;
        this.board = overlay(held);
    }

    @Override
    public Board board() {
        return board;
    }

    /**
     * Answers the ranks of the items of the kind that hold the priority now: each item as the read
     * found it, or as the window saw it where the read did not reach it.
     */
    @Override
    public List<Double> ranks(final boolean story, final String priority) {
        final List<Double> ranks = new ArrayList<>();
        for (final org.fuin.porelo.issues.api.model.Issue item : known()) {
            if (IssueMapping.STORY_TYPE.equals(item.type()) != story
                    || !priority.equals(priorityOf(item))) {
                continue;
            }
            if (item.fields().get(new FieldName(FieldNames.RANK))
                    instanceof final FieldValue.Number rank) {
                ranks.add(rank.value().doubleValue());
            }
        }
        return ranks;
    }

    /** Every issue known: each seen as the read found it, then those only the read reached. */
    private List<org.fuin.porelo.issues.api.model.Issue> known() {
        final List<org.fuin.porelo.issues.api.model.Issue> known = new ArrayList<>();
        final Set<IssueRef> taken = new LinkedHashSet<>();
        for (final String id : new java.util.TreeSet<>(seen.ids())) {
            final org.fuin.porelo.issues.api.model.Issue held = seen.issue(id);
            final org.fuin.porelo.issues.api.model.@Nullable Issue now =
                    read.issues().get(held.ref());
            known.add(now == null ? held : now);
            taken.add(held.ref());
        }
        read.issues()
                .forEach(
                        (ref, issue) -> {
                            if (!taken.contains(ref)) {
                                known.add(issue);
                            }
                        });
        return known;
    }

    /**
     * Answers an unlisted issue's links as the read found them, the items it blocks among every
     * issue known, and every item of the project the window saw, placed on the board or not.
     */
    @Override
    public UnlistedLinks unlisted(final String issue) {
        final org.fuin.porelo.issues.api.model.@Nullable Issue held = seen.find(issue);
        final IssueRef ref = held == null ? new IssueRef(issue) : held.ref();
        final org.fuin.porelo.issues.api.model.@Nullable Issue now = read.issues().get(ref);
        if (now == null) {
            throw new StoreException.Changed(List.of(issue));
        }
        final IssueRef parent = now.parent();
        final List<String> blockers = new ArrayList<>();
        now.blockedBy().forEach(each -> blockers.add(named(each)));
        final Set<String> blocked = new LinkedHashSet<>();
        for (final org.fuin.porelo.issues.api.model.Issue each : known()) {
            final String id = seen.idOf(each.ref());
            if (id != null && each.blockedBy().contains(now.ref())) {
                blocked.add(id);
            }
        }
        final Set<String> items = new LinkedHashSet<>();
        board.issues().forEach(item -> items.add(item.id()));
        board.stories().forEach(item -> items.add(item.id()));
        for (final String id : new java.util.TreeSet<>(seen.ids())) {
            final org.fuin.porelo.issues.api.model.Issue each = seen.issue(id);
            if (each.onBoard() || each.archived()) {
                items.add(id);
            }
        }
        return new UnlistedLinks(
                parent == null ? null : named(parent), blockers, true, items, blocked);
    }

    /** An issue's planner id, its reference for one that is no item of the board. */
    private String named(final IssueRef ref) {
        final String id = seen.idOf(ref);
        return id == null ? ref.value() : id;
    }

    private String priorityOf(final org.fuin.porelo.issues.api.model.Issue item) {
        final String words = FieldValues.words(item.fields().get(new FieldName(options.field())));
        final String read = words == null ? null : options.read(words);
        return read == null ? "Medium" : read;
    }

    private Board overlay(final Board held) {
        final List<Issue> issues = new ArrayList<>();
        for (final Issue item : held.issues()) {
            issues.add(issue(item, held));
        }
        final Map<String, String> states = new LinkedHashMap<>();
        issues.forEach(item -> states.put(item.id(), item.state()));
        final List<Story> stories = new ArrayList<>();
        for (final Story item : held.stories()) {
            stories.add(story(item, states));
        }
        return new Board(
                held.revision(),
                held.workflow(),
                stories,
                issues,
                held.repositories(),
                held.faults(),
                held.tracked(),
                held.unlisted(),
                held.repositoryWarnings(),
                held.takes());
    }

    private org.fuin.porelo.issues.api.model.@Nullable Issue now(final String id) {
        final org.fuin.porelo.issues.api.model.Issue held = seen.find(id);
        return held == null ? null : read.issues().get(held.ref());
    }

    private Issue issue(final Issue item, final Board held) {
        final org.fuin.porelo.issues.api.model.Issue now = now(item.id());
        if (now == null) {
            return item;
        }
        final List<String> blockers = new ArrayList<>();
        for (final IssueRef ref : now.blockedBy()) {
            // A blocker the board holds as an issue; one off it stays one of the waits the board
            // holds.
            final String id = seen.idOf(ref);
            if (id != null && held.issue(id).isPresent()) {
                blockers.add(id);
            }
        }
        final IssueRef parent = now.parent();
        return new Issue(
                item.id(),
                item.repository(),
                item.title(),
                stateOf(now, item.state(), false),
                item.size(),
                blockers,
                parentOf(now, parent == null ? null : seen.idOf(parent), held),
                item.link(),
                item.text(),
                item.worker(),
                item.risk(),
                item.estimate(),
                item.minutes(),
                item.tokens(),
                options.read(FieldValues.words(now.fields().get(new FieldName(options.field())))),
                item.warnings(),
                item.waitsOn(),
                item.version(),
                item.labels(),
                item.stateSince(),
                item.created(),
                item.plan(),
                item.names());
    }

    /**
     * The parent an issue keeps as the whole read maps it: an issue of its own repository, never a
     * story, whose issues it is one of, nor an issue of another repository.
     */
    private @Nullable String parentOf(
            final org.fuin.porelo.issues.api.model.Issue now,
            final @Nullable String parent,
            final Board held) {
        if (parent == null || held.story(parent).isPresent()) {
            return null;
        }
        final org.fuin.porelo.issues.api.model.Issue above = seen.find(parent);
        return above != null && above.scope().equals(now.scope()) ? parent : null;
    }

    private Story story(final Story item, final Map<String, String> states) {
        final org.fuin.porelo.issues.api.model.Issue now = now(item.id());
        final boolean issueRead = item.issues().stream().anyMatch(id -> now(id) != null);
        if (now == null && !issueRead) {
            return item;
        }
        final List<String> issues = new ArrayList<>();
        if (now == null) {
            issues.addAll(item.issues());
        } else {
            for (final IssueRef ref : now.children()) {
                final String id = seen.idOf(ref);
                if (id != null) {
                    issues.add(id);
                }
            }
            // An issue only the story's body names has no place among the sub-issues; it stays.
            final List<String> shown = seen.childrenOf(item.id());
            item.issues().stream()
                    .filter(id -> !shown.contains(id) && !issues.contains(id))
                    .forEach(issues::add);
        }
        String state = now == null ? item.state() : stateOf(now, item.state(), true);
        final boolean open = now == null ? !workflow.closed().contains(state) : now.open();
        if (open) {
            // An open story stands where its issues as they stand now put it.
            final List<String> issueStates = new ArrayList<>();
            issues.forEach(
                    id -> {
                        final String each = states.get(id);
                        if (each != null) {
                            issueStates.add(each);
                        }
                    });
            final String derived = storyStates.storyState(issueStates);
            if (derived != null) {
                state = derived;
            } else if (now != null && storyStates.fault().isEmpty()) {
                // With no issue left it stands in its own column, as the whole read maps it.
                state =
                        workflow.ownState(
                                now.column(),
                                item.issuesWhole() && issueStates.size() == issues.size(),
                                new ArrayList<>());
            }
        }
        return new Story(
                item.id(),
                item.title(),
                state,
                item.priority(),
                item.size(),
                issues,
                item.description(),
                item.link(),
                item.issuesWhole(),
                item.closedAt(),
                item.warnings(),
                item.version(),
                item.labels(),
                item.created(),
                item.names());
    }

    /**
     * The state an item stands in now. An issue's column is the truth, as the board takes it,
     * whether the issue is open or closed; one without a column stands in the first state, and one
     * in a column the workflow lacks in the state held. A closed story stands in the closed state
     * its reason names; an open one in the state held unless that is closed.
     */
    private String stateOf(
            final org.fuin.porelo.issues.api.model.Issue now,
            final String held,
            final boolean story) {
        final List<String> closed = workflow.closed();
        if (!story) {
            final String column = now.column();
            if (column == null) {
                return workflow.states().getFirst();
            }
            return workflow.states().contains(column) ? column : held;
        }
        if (!now.open()) {
            return now.closeReason() == CloseReason.NOT_PLANNED
                    ? closed.getLast()
                    : closed.getFirst();
        }
        if (closed.contains(held)) {
            return workflow.states().stream()
                    .filter(s -> !closed.contains(s))
                    .findFirst()
                    .orElse(held);
        }
        return held;
    }
}
