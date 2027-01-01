package org.fuin.porelo.planner.store.issues;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.Correction;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/**
 * Maps a tracker's items to the planner's stories and issues and back. An item a person edited by
 * hand into something the board cannot hold is shown, warned where it cannot be held; only an item
 * that cannot be named, or one of a repository the project does not plan, is left out as a fault.
 * Never a crash.
 */
public final class IssueMapping {

    /**
     * The name of the issue type that makes an issue of the project's own repository a story,
     * matched exactly; a label makes none.
     */
    public static final String STORY_TYPE = "Story";

    /** The sizes a {@code Size} field may hold. */
    public static final List<String> SIZES = List.of("XS", "S", "M", "L", "XL");

    /** The reason of an item closed as its work was done. */
    public static final String COMPLETED = "completed";

    /** The reason of an item closed without its work, which reads as a rejection. */
    public static final String NOT_PLANNED = "notPlanned";

    /** The highest rank, as an issue's head allows it. */
    public static final int MOST_RANK = 99_999;

    /**
     * The stories and issues an item set maps to, and what was left out.
     *
     * @param stories the stories, by priority and then rank
     * @param issues the issues, by priority and then rank
     * @param faults one fixed sentence per item left out or shown other than the tracker holds it
     * @param outside the node ids of the sub-issues a story was named to have outside the project,
     *     each once
     */
    public record Mapped(
            List<Story> stories, List<Issue> issues, List<String> faults, List<String> outside) {

        /** Copies the lists. */
        public Mapped {
            stories = List.copyOf(stories);
            issues = List.copyOf(issues);
            faults = List.copyOf(faults);
            outside = List.copyOf(outside);
        }
    }

    /** What one item's mapping reads of the rest of the board, as a whole mapping found it. */
    public interface Around {

        /**
         * The item of an issue of the project's repositories, an archived one too.
         *
         * @param issueId the issue's node id
         * @return the item, or null for none
         */
        @Nullable ItemView item(String issueId);

        /**
         * The id of such an item's issue.
         *
         * @param issueId the issue's node id
         * @return the id, or null for none
         */
        @Nullable String idOf(String issueId);

        /**
         * Whether the id of such an item's issue names another item that is not archived too.
         *
         * @param issueId the issue's node id
         * @return true for an id on two items
         */
        boolean twice(String issueId);

        /**
         * The id of the item of the project's repositories a person's word names, an archived one
         * too: the same word, else the one id that differs from it in upper and lower case alone.
         *
         * @param word the word
         * @return the id, or null when it names none, or more than one
         */
        @Nullable String named(String word);

        /**
         * Whether an id names issues the board holds twice.
         *
         * @param id the id
         * @return true for such an id
         */
        boolean twiceIssue(String id);

        /**
         * The issue of an id the board places once, as mapped.
         *
         * @param id the id
         * @return the issue, or null for an id the board does not place so
         */
        @Nullable Issue placed(String id);
    }

    /**
     * Where an item stands in the board's order: by priority, then rank, then the text its tracker
     * sorts it by, and its id where two share one.
     *
     * @param priority the index of its priority among {@link Story#PRIORITIES}
     * @param rank its rank, past {@link #MOST_RANK} for none readable
     * @param sortKey the text its tracker sorts it by, compared character by character
     * @param id its id
     */
    public record Place(int priority, int rank, String sortKey, String id)
            implements Comparable<Place> {

        @Override
        public int compareTo(final Place other) {
            int order = Integer.compare(priority, other.priority);
            if (order == 0) {
                order = Integer.compare(rank, other.rank);
            }
            if (order == 0) {
                order = sortKey.compareTo(other.sortKey);
            }
            return order == 0 ? id.compareTo(other.id) : order;
        }
    }

    /**
     * The stories and issues an item set maps to, with the place of each in the board's order.
     *
     * @param mapped the stories, the issues and the faults
     * @param storyPlaces each story's place, in the stories' order
     * @param issuePlaces each issue's place, in the issues' order
     */
    public record Placed(Mapped mapped, List<Place> storyPlaces, List<Place> issuePlaces) {

        /** Copies the lists. */
        public Placed {
            storyPlaces = List.copyOf(storyPlaces);
            issuePlaces = List.copyOf(issuePlaces);
        }
    }

    /**
     * An item's place in the board's order.
     *
     * @param item the item
     * @param options the tracker's options for the planner's priorities
     * @return its place
     */
    public static Place placeOf(final ItemView item, final PriorityOptions options) {
        return new Place(
                priorityIndex(item, options), rankOf(item), item.names().sortKey(), item.issueId());
    }

    /**
     * Maps one issue again, as a whole mapping maps it, when no link of the board has changed since
     * the mapping before: its own item may hold another state, other fields or another text, but
     * the same links, so whether its parent was cut as a circle or as a sub-issue's is taken from
     * the issue as mapped before.
     *
     * @param item its item now
     * @param config what the items are mapped by
     * @param pastPage the item ids of items read past one page of the tracker's answer
     * @param waits the blockers that are no items of the project, by their node ids, as last read
     * @param parents the parents that are no items of the project, by their node ids, each with
     *     whether it is archived
     * @param around the rest of the board
     * @param before the issue as mapped before
     * @return the issue, with the correction of its state offered as a whole mapping offers it
     */
    public static Issue issueAgain(
            final ItemView item,
            final Mapping config,
            final Set<String> pastPage,
            final Map<String, Waited> waits,
            final Map<String, Boolean> parents,
            final Around around,
            final Issue before) {
        final Workflow workflow = config.workflow();
        final String id = Objects.requireNonNull(idOf(item));
        Issue issue = issue(id, item, around, config, pastPage, waits, parents);
        if (hasKind(before.warnings(), Warning.PARENT_CIRCLE)) {
            issue = relinked(issue, null, issue.blockedBy(), List.of(Warning.parentCircle()));
        }
        if (hasKind(before.warnings(), Warning.SUB_ISSUE_OF_SUB_ISSUE)) {
            issue = relinked(issue, null, issue.blockedBy(), List.of(Warning.subIssueOfSubIssue()));
        }
        issue = cutDangling(issue, other -> around.placed(other) == null);
        final Issue parent = issue.parent() == null ? null : around.placed(issue.parent());
        if (parent != null) {
            issue =
                    issue.withWorkerAndRisk(
                            parent.worker(), Risk.highest(List.of(issue.risk(), parent.risk())));
        }
        issue = outsideWorkflow(issue, workflow);
        final Correction move = config.corrects() ? Correction.ofState(workflow) : null;
        return issue.withWarnings(
                offering(issue.warnings(), move, Set.of(Warning.STATE_OUTSIDE_WORKFLOW)));
    }

    /**
     * Maps one story again, as a whole mapping maps it, from the board's issues as they stand.
     *
     * @param item its item now
     * @param config what the items are mapped by
     * @param pastPage the item ids of items read past one page of the tracker's answer
     * @param states derives an open story's state from its issues'
     * @param around the rest of the board, its issues as they stand
     * @return the story, with the correction of its priority offered as a whole mapping offers it
     */
    public static Story storyAgain(
            final ItemView item,
            final Mapping config,
            final Set<String> pastPage,
            final StoryStates states,
            final Around around) {
        final Workflow workflow = config.workflow();
        final Story story =
                story(
                        Objects.requireNonNull(idOf(item)),
                        item,
                        around,
                        pastPage,
                        states,
                        workflow,
                        config.options(),
                        config.tracker(),
                        new LinkedHashSet<>());
        final Correction priority = Correction.ofPriority(config.priorities());
        return story.withWarnings(
                offering(
                        story.warnings(),
                        priority,
                        Set.of(Warning.NO_PRIORITY, Warning.UNKNOWN_PRIORITY)));
    }

    /**
     * The fault a whole mapping names for an issue's item whose body's sections are unclear.
     *
     * @param item the item
     * @return the fault, or empty for none
     */
    public static java.util.Optional<String> bodyFault(final ItemView item) {
        return unclearBody(item).map(repair -> where(item) + repair);
    }

    /**
     * Whether an item is a story of the project: typed Story, in the repository that holds the
     * stories.
     *
     * @param config what the items are mapped by
     * @param item the item
     * @return true for a story
     */
    public static boolean isStoryOf(final Mapping config, final ItemView item) {
        return storyOf(config, item);
    }

    private static boolean hasKind(final List<Warning> warnings, final String kind) {
        return warnings.stream().anyMatch(warning -> warning.kind().equals(kind));
    }

    /** The heading of a story's section that lists the issues of other stories it needs too. */
    public static final String ALSO_NEEDS = "Also needs";

    /**
     * A line that names one issue, as an entry of a list or alone; its id is not read for a form.
     */
    private static final Pattern REFERENCE = Pattern.compile("(?:[-*]\\s*)?(\\S+)");

    private IssueMapping() {}

    /**
     * Maps local items with the same fields and link warnings, without a forge or external waits.
     *
     * @param items the local items
     * @param workflow the workflow
     * @param repositories the project's repositories, its own first
     * @param states derives a story's state
     * @return the mapped items and faults
     */
    public static Mapped local(
            final Collection<ItemView> items,
            final Workflow workflow,
            final List<String> repositories,
            final StoryStates states) {
        return read(
                items,
                Set.of(),
                new Mapping(
                        workflow,
                        repositories,
                        null,
                        null,
                        false,
                        List.of(),
                        PriorityOptions.WORDS,
                        null),
                states,
                Map.of());
    }

    /**
     * What the items are mapped by; for local items no correction is offered, and without
     * priorities the organization's field holds, no priority's.
     *
     * @param workflow the workflow
     * @param repositories the project's repositories, its own first
     * @param forge the forge the items stand on, or null for none
     * @param owner the owner of the project, or null for none
     * @param corrects whether an issue's state outside the workflow is offered a correction
     * @param priorities the priorities the tracker's field holds
     * @param options the tracker's options for the planner's priorities
     * @param tracker the name of the tracker to show, or null for one without a name
     */
    public record Mapping(
            Workflow workflow,
            List<String> repositories,
            @Nullable URI forge,
            @Nullable String owner,
            boolean corrects,
            List<String> priorities,
            PriorityOptions options,
            @Nullable String tracker) {

        /** The repository that holds the stories. */
        String own() {
            return repositories.getFirst();
        }
    }

    /**
     * The item's warnings with the correction given on each of the kinds named, the others as they
     * are.
     */
    private static List<Warning> offering(
            final List<Warning> warnings,
            final @Nullable Correction correction,
            final Set<String> kinds) {
        if (correction == null) {
            return warnings;
        }
        return warnings.stream()
                .map(
                        warning ->
                                kinds.contains(warning.kind())
                                        ? warning.offering(correction)
                                        : warning)
                .toList();
    }

    /**
     * Maps the items as the tracker's mapping gives them: archived items are not on the board, and
     * an issue blocked by an issue that is no item of the project waits on it, with its state as
     * read.
     *
     * @param items every item of the project
     * @param pastPage the item ids of items read past one page of the tracker's answer, each shown
     *     warned
     * @param config what the items are mapped by
     * @param states derives an open story's state from its issues'
     * @param waits the blockers that are no items of the project, by their node ids, as last read
     * @return the stories, the issues and the faults
     */
    public static Mapped read(
            final Collection<ItemView> items,
            final Set<String> pastPage,
            final Mapping config,
            final StoryStates states,
            final Map<String, Waited> waits) {
        return readPlaced(items, pastPage, config, states, waits, Map.of()).mapped();
    }

    /**
     * Maps the items as {@link #read(Collection, Set, Mapping, StoryStates, Map)} does, and gives
     * each story's and issue's place in the board's order beside it.
     *
     * @param items every item of the project
     * @param pastPage the item ids of items read past one page of the tracker's answer
     * @param config what the items are mapped by
     * @param states derives an open story's state from its issues'
     * @param waits the blockers that are no items of the project, by their node ids, as last read
     * @param parents the parents that are no items of the project, by their node ids, each with
     *     whether it is archived
     * @return the stories, the issues and the faults, with their places
     */
    public static Placed readPlaced(
            final Collection<ItemView> items,
            final Set<String> pastPage,
            final Mapping config,
            final StoryStates states,
            final Map<String, Waited> waits,
            final Map<String, Boolean> parents) {
        final Workflow workflow = config.workflow();
        final List<String> faults = new ArrayList<>();
        // A workflow the rule cannot read is the board's fault; its open stories get no state.
        states.fault().ifPresent(faults::add);
        // Only an item that cannot be named, or one of a repository the project does not plan,
        // stays off the board as a fault; every other is shown, warned where it cannot be held.
        final List<ItemView> candidates = new ArrayList<>();
        final Map<String, Integer> named = new HashMap<>();
        for (final ItemView item : items) {
            final String id = idOf(item);
            if (id == null) {
                faults.add(where(item) + " has no id a board can hold and is left out");
                continue;
            }
            if (!config.repositories().contains(item.repository())) {
                if (!item.archived()) {
                    faults.add(
                            where(item)
                                    + " lies outside the project's repositories and is left out");
                }
                continue;
            }
            candidates.add(item);
            if (!item.archived()) {
                named.merge(id, 1, Integer::sum);
            }
        }
        final Context context = new Context(config);
        final List<ItemView> live = new ArrayList<>();
        for (final ItemView item : candidates) {
            final String id = Objects.requireNonNull(idOf(item));
            context.byIssueId.put(item.issueId(), item);
            context.idOf.put(item.issueId(), id);
            context.ids.add(id);
            if (!item.archived()) {
                live.add(item);
                if (named.getOrDefault(id, 0) > 1) {
                    // Every copy is warned, so the board takes the id on each.
                    context.twice.add(item.issueId());
                }
            }
        }

        final Map<String, ItemView> issueItems = new LinkedHashMap<>();
        final Map<String, ItemView> storyItems = new LinkedHashMap<>();
        final List<ItemView> twiceIssueItems = new ArrayList<>();
        final List<ItemView> twiceStoryItems = new ArrayList<>();
        for (final ItemView item : live) {
            final String id = Objects.requireNonNull(context.idOf.get(item.issueId()));
            final boolean twice = context.twice.contains(item.issueId());
            if (context.storyOf(item)) {
                if (twice) {
                    twiceStoryItems.add(item);
                } else {
                    storyItems.put(id, item);
                }
            } else if (twice) {
                twiceIssueItems.add(item);
            } else {
                issueItems.put(id, item);
            }
        }

        final Map<String, Issue> issues = new LinkedHashMap<>();
        for (final Map.Entry<String, ItemView> entry : issueItems.entrySet()) {
            issues.put(
                    entry.getKey(),
                    issue(
                            entry.getKey(),
                            entry.getValue(),
                            context,
                            config,
                            pastPage,
                            waits,
                            parents));
        }
        final List<Map.Entry<Issue, ItemView>> twiceIssues = new ArrayList<>();
        for (final ItemView item : twiceIssueItems) {
            final String id = Objects.requireNonNull(context.idOf.get(item.issueId()));
            final Issue issue = issue(id, item, context, config, pastPage, waits, parents);
            // Its id names another item too: no issue can stand under it, nor it under one.
            twiceIssues.add(
                    Map.entry(
                            relinked(issue, null, issue.blockedBy(), List.of(Warning.idTwice())),
                            item));
        }
        cutCycles(issues);
        cutSubSubIssues(issues);
        // A link to one of the project's items the board does not show, such as an archived one.
        final Set<String> shown = Set.copyOf(issues.keySet());
        cutDangling(issues, id -> !shown.contains(id));
        workedAsParents(issues);
        for (final String id : List.copyOf(issues.keySet())) {
            final Issue issue = Objects.requireNonNull(issues.get(id));
            if (workflow.states().contains(issue.state())) {
                continue;
            }
            // Shown in its own state, warned, under its story; a move into the workflow repairs it.
            issues.put(id, outsideWorkflow(issue, workflow));
        }
        // A copy of an id named twice takes the same steps: it stands under no issue and none
        // under it, so no circle or deeper chain runs through it, but its state and its links are
        // warned and cut as any issue's are.
        final Set<String> placed = Set.copyOf(issues.keySet());
        twiceIssues.replaceAll(
                entry ->
                        Map.entry(
                                outsideWorkflow(
                                        cutDangling(entry.getKey(), id -> !placed.contains(id)),
                                        workflow),
                                entry.getValue()));
        for (final String id : issues.keySet()) {
            final ItemView item = Objects.requireNonNull(issueItems.get(id));
            unclearBody(item).ifPresent(repair -> faults.add(where(item) + repair));
        }

        final Set<String> twiceIds = new HashSet<>();
        twiceIssues.forEach(entry -> twiceIds.add(entry.getKey().id()));
        context.placed = issues;
        context.twiceIds = twiceIds;
        final List<Map.Entry<Story, ItemView>> stories = new ArrayList<>();
        final Set<String> outside = new LinkedHashSet<>();
        for (final Map.Entry<String, ItemView> entry : storyItems.entrySet()) {
            stories.add(
                    Map.entry(
                            story(
                                    entry.getKey(),
                                    entry.getValue(),
                                    context,
                                    pastPage,
                                    states,
                                    workflow,
                                    config.options(),
                                    config.tracker(),
                                    outside),
                            entry.getValue()));
        }
        for (final ItemView item : twiceStoryItems) {
            final String id = Objects.requireNonNull(context.idOf.get(item.issueId()));
            final Story story =
                    story(
                            id,
                            item,
                            context,
                            pastPage,
                            states,
                            workflow,
                            config.options(),
                            config.tracker(),
                            outside);
            stories.add(
                    Map.entry(
                            story.withWarnings(withAdded(story.warnings(), Warning.idTwice())),
                            item));
        }

        // A state is set right by a move the person picks, a story's priority by one the
        // organization's field holds; a story's state, an issue's priority and every other warning
        // only by hand.
        final Correction move = config.corrects() ? Correction.ofState(workflow) : null;
        final Correction priority = Correction.ofPriority(config.priorities());
        final Comparator<ItemView> order = byPriorityThenRank(config.options());
        final List<Map.Entry<Story, ItemView>> storyOrder =
                stories.stream().sorted(Comparator.comparing(Map.Entry::getValue, order)).toList();
        final List<Story> sortedStories =
                storyOrder.stream()
                        .map(Map.Entry::getKey)
                        .map(
                                story ->
                                        story.withWarnings(
                                                offering(
                                                        story.warnings(),
                                                        priority,
                                                        Set.of(
                                                                Warning.NO_PRIORITY,
                                                                Warning.UNKNOWN_PRIORITY))))
                        .toList();
        final List<Map.Entry<Issue, ItemView>> all = new ArrayList<>();
        issues.values()
                .forEach(
                        issue ->
                                all.add(
                                        Map.entry(
                                                issue,
                                                Objects.requireNonNull(
                                                        issueItems.get(issue.id())))));
        all.addAll(twiceIssues);
        final List<Map.Entry<Issue, ItemView>> issueOrder =
                all.stream().sorted(Comparator.comparing(Map.Entry::getValue, order)).toList();
        final List<Issue> sortedIssues =
                issueOrder.stream()
                        .map(Map.Entry::getKey)
                        .map(
                                issue ->
                                        issue.withWarnings(
                                                offering(
                                                        issue.warnings(),
                                                        move,
                                                        Set.of(Warning.STATE_OUTSIDE_WORKFLOW))))
                        .toList();
        return new Placed(
                new Mapped(sortedStories, sortedIssues, faults, List.copyOf(outside)),
                storyOrder.stream()
                        .map(entry -> placeOf(entry.getValue(), config.options()))
                        .toList(),
                issueOrder.stream()
                        .map(entry -> placeOf(entry.getValue(), config.options()))
                        .toList());
    }

    /**
     * What an item's mapping reads beside it: the project's items by their issues' node ids and
     * their ids, the node ids of the items whose id names another item too, and, once the issues
     * are mapped, those the board places and the ids of issues it holds twice.
     */
    private static final class Context implements Around {
        private final Mapping config;
        private final Map<String, ItemView> byIssueId = new HashMap<>();
        private final Map<String, String> idOf = new HashMap<>();

        /** The values of {@link #idOf}, so an Also-needs line is checked without a scan. */
        private final Set<String> ids = new HashSet<>();

        private final Set<String> twice = new HashSet<>();

        private Map<String, Issue> placed = Map.of();

        private Set<String> twiceIds = Set.of();

        private Context(final Mapping config) {
            this.config = config;
        }

        /** Whether an item is a story: typed Story, in the repository that holds the stories. */
        private boolean storyOf(final @Nullable ItemView item) {
            return IssueMapping.storyOf(config, item);
        }

        @Override
        public @Nullable ItemView item(final String issueId) {
            return byIssueId.get(issueId);
        }

        @Override
        public @Nullable String idOf(final String issueId) {
            return idOf.get(issueId);
        }

        @Override
        public boolean twice(final String issueId) {
            return twice.contains(issueId);
        }

        @Override
        public @Nullable String named(final String word) {
            return IssueMapping.named(ids, word);
        }

        @Override
        public boolean twiceIssue(final String id) {
            return twiceIds.contains(id);
        }

        @Override
        public @Nullable Issue placed(final String id) {
            return placed.get(id);
        }
    }

    /**
     * The one id a person's word names: the same, else the only one that differs from it in upper
     * and lower case alone.
     *
     * @param ids the ids
     * @param word the word
     * @return the id, or null when it names none, or more than one
     */
    public static @Nullable String named(final Set<String> ids, final String word) {
        if (ids.contains(word)) {
            return word;
        }
        final List<String> alike = ids.stream().filter(word::equalsIgnoreCase).limit(2).toList();
        return alike.size() == 1 ? alike.getFirst() : null;
    }

    /** Whether an item is a story: typed Story, in the repository that holds the stories. */
    private static boolean storyOf(final Mapping config, final @Nullable ItemView item) {
        return item != null && isStory(item) && item.repository().equals(config.own());
    }

    /** The issue with another parent and other blockers, and the warnings added it lacks. */
    private static Issue relinked(
            final Issue issue,
            final @Nullable String parent,
            final List<String> blockedBy,
            final List<Warning> added) {
        List<Warning> warnings = issue.warnings();
        for (final Warning warning : added) {
            warnings = withAdded(warnings, warning);
        }
        return new Issue(
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.size(),
                blockedBy,
                parent,
                issue.link(),
                issue.text(),
                issue.worker(),
                issue.risk(),
                issue.estimate(),
                issue.minutes(),
                issue.tokens(),
                issue.priority(),
                warnings,
                issue.waitsOn(),
                issue.version(),
                issue.labels(),
                issue.stateSince(),
                issue.created(),
                issue.plan(),
                issue.names());
    }

    /** The warnings with one more, each kind once. */
    private static List<Warning> withAdded(final List<Warning> warnings, final Warning warning) {
        if (warnings.contains(warning)) {
            return warnings;
        }
        final List<Warning> more = new ArrayList<>(warnings);
        more.add(warning);
        return more;
    }

    /**
     * The project values and issue Priority option, by field name, as the planner writes them.
     *
     * @param options the tracker's options for the planner's priorities
     * @param issue the issue
     * @param priority its priority, one of {@link Story#PRIORITIES}
     * @param rank its rank within its priority
     * @return the values
     */
    public static Map<String, String> fields(
            final PriorityOptions options,
            final Issue issue,
            final String priority,
            final int rank) {
        final Map<String, String> fields = new LinkedHashMap<>();
        fields.put(FieldNames.STATUS, issue.state());
        fields.put(FieldNames.PRIORITY, options.option(issue.id(), priority));
        fields.put(FieldNames.RANK, Integer.toString(rank));
        if (issue.size() != null) {
            fields.put(FieldNames.SIZE, issue.size());
        }
        fields.put(FieldNames.WORKER, worker(issue.worker()));
        fields.put(FieldNames.RISK, issue.risk().spelled());
        return fields;
    }

    /**
     * The project values and issue Priority option of a story, by field name; a story has no {@code
     * Status}, as it follows its issues while open and ends by being closed.
     *
     * @param options the tracker's options for the planner's priorities
     * @param story the story
     * @param rank its rank within its priority
     * @return the values
     */
    public static Map<String, String> fields(
            final PriorityOptions options, final Story story, final int rank) {
        final Map<String, String> fields = new LinkedHashMap<>();
        fields.put(FieldNames.PRIORITY, options.option(story.id(), story.priority()));
        fields.put(FieldNames.RANK, Integer.toString(rank));
        if (story.size() != null) {
            fields.put(FieldNames.SIZE, story.size());
        }
        return fields;
    }

    private static Issue issue(
            final String id,
            final ItemView item,
            final Around around,
            final Mapping config,
            final Set<String> pastPage,
            final Map<String, Waited> waits,
            final Map<String, Boolean> parents) {
        final Workflow workflow = config.workflow();
        final String status = item.fields().getOrDefault(FieldNames.STATUS, "");
        // Status is the truth, never the tracker's open or closed nor its close reason: an issue
        // without a Status stands in the workflow's first state, and none is written.
        final String state = status.isEmpty() ? workflow.states().get(0) : status;
        List<Warning> warnings = new ArrayList<>();
        if (item.open()) {
            if (workflow.closed().contains(state)) {
                warnings = withAdded(warnings, Warning.openUnderClosedState());
            }
        } else if (workflow.states().contains(state) && !workflow.closed().contains(state)) {
            // Only under an open state of the workflow: one outside it is warned for that.
            warnings = withAdded(warnings, Warning.closedUnderOpenState());
        }
        String parent = null;
        if (item.parentIssueId() != null) {
            final ItemView parentItem = around.item(item.parentIssueId());
            // A tracker's list may hold an archived item or leave it out, as one removed.
            if (parentItem == null
                    ? parents.getOrDefault(item.parentIssueId(), false)
                    : parentItem.archived()) {
                warnings = withAdded(warnings, Warning.parentArchived(item.parentIssueId()));
            } else if (parentItem == null) {
                warnings = withAdded(warnings, Warning.parentOutsideProject());
            } else if (!storyOf(config, parentItem)) {
                // Under a story it is the story's issue; under an issue, a Porelo sub-issue.
                if (around.twice(parentItem.issueId())) {
                    warnings = withAdded(warnings, Warning.dependsOnUnplaced());
                } else if (!parentItem.repository().equals(item.repository())) {
                    warnings = withAdded(warnings, Warning.parentInOtherRepository());
                } else {
                    parent = Objects.requireNonNull(around.idOf(parentItem.issueId()));
                }
            }
        }
        final List<String> blockedBy = new ArrayList<>();
        final List<Wait> waitsOn = new ArrayList<>();
        for (final String blocker : item.blockedByIds()) {
            final ItemView blocking = around.item(blocker);
            if (blocking == null) {
                // No item of the project: the issue stays on the board and waits on it.
                if (config.forge() == null) {
                    warnings = withAdded(warnings, Warning.blockerOutsideProject());
                } else {
                    waitsOn.add(wait(item, blocker, waits));
                }
            } else if (storyOf(config, blocking)) {
                warnings = withAdded(warnings, Warning.blockedByStory());
            } else if (blocking.archived()) {
                if (blocking.open()) {
                    // Open work archived by hand: the board cannot place it, so the link is cut.
                    warnings = withAdded(warnings, Warning.dependsOnUnplaced());
                } else {
                    // Closed and archived, as a tracker may archive finished work on its own: a
                    // done
                    // wait, as a closed blocker outside the project is.
                    waitsOn.add(
                            Wait.isReference(blocker)
                                    ? new Wait(blocker, true, blocking.link())
                                    : Wait.unreadable());
                }
            } else if (around.twice(blocking.issueId())) {
                warnings = withAdded(warnings, Warning.dependsOnUnplaced());
            } else {
                blockedBy.add(Objects.requireNonNull(around.idOf(blocking.issueId())));
            }
        }
        if (isStory(item)) {
            // Marked a story outside the repository that holds the stories: shown as an issue.
            warnings = withAdded(warnings, Warning.storyOutsideOwnRepository());
        }
        if (pastPage.contains(item.itemId())) {
            warnings = withAdded(warnings, Warning.pastOnePage());
        }
        // A blocker the tracker counts but does not name is one the person's login cannot read.
        for (int unseen = 0; unseen < item.unseenBlockers(); unseen++) {
            waitsOn.add(Wait.unreadable());
        }
        final List<Warning> found = new ArrayList<>();
        final String size = choice(item, FieldNames.SIZE, SIZES, Warning.unknownSize(), found);
        final String priority = priority(item, config.options(), found);
        final Double estimate = figure(item, FieldNames.ESTIMATE, found);
        final Double minutes = figure(item, FieldNames.MINUTES, found);
        // The board keeps neither the VM minutes nor the stages; each is still warned, as no stage
        // is saved over it.
        figure(item, FieldNames.VM_MINUTES, found);
        final Double tokens = figure(item, FieldNames.TOKENS, found);
        figure(item, FieldNames.STAGES, found);
        final Worker worker = workerOf(item);
        if (worker == null) {
            warnings = withAdded(warnings, Warning.unknownWorker());
        }
        final Risk risk = riskOf(item);
        if (risk == null) {
            warnings = withAdded(warnings, Warning.unknownRisk());
        }
        String body = item.body();
        if (body.length() > BodySections.LONGEST) {
            // The text itself is a person's and not repeated.
            found.add(Warning.bodyTooLong(config.tracker()));
            body = "";
        }
        for (final Warning warning : found) {
            warnings = withAdded(warnings, warning);
        }
        return new Issue(
                id,
                item.repository(),
                item.title(),
                state,
                size,
                blockedBy,
                parent,
                item.link(),
                body,
                // Shown as an agent's and at the highest care, held by its warning until a person
                // sets it.
                worker == null ? Worker.AGENT : worker,
                risk == null ? Risk.HARM : risk,
                estimate,
                minutes,
                tokens,
                priority,
                warnings,
                waitsOn,
                ItemVersions.of(item),
                labels(item),
                // Only a Status the project holds has a time; the state's default has none.
                item.fields().containsKey(FieldNames.STATUS) ? item.statusSince() : null,
                item.created(),
                // An empty field, or a project without it, holds the issue in no plan; its text is
                // read as it stands and judged where a plan reads it.
                item.fields().get(FieldNames.PLAN),
                item.names());
    }

    /**
     * The wait on a blocker that is no item of the project: named as the tracker names it, done
     * when the tracker has it closed, and unknown when it could not be read; a blocker the tracker
     * names in no form an address can have is a wait on something not readable.
     */
    public static Wait wait(
            final ItemView item, final String blocker, final Map<String, Waited> waits) {
        final Waited read = waits.get(blocker);
        URI link = read == null ? null : read.link();
        for (final ItemView.Blocker named : item.blockers()) {
            if (link == null && named.issueId().equals(blocker)) {
                link = named.link();
            }
        }
        // Without a link nothing told of it but its id, so what it names is not known.
        if (link == null || !Wait.isReference(blocker)) {
            return Wait.unreadable();
        }
        return new Wait(blocker, read == null ? null : read.closed(), link);
    }

    /** The most minutes an issue's work is read as having taken, its stages together. */
    static final double MOST_TAKEN = 10_000_000;

    /**
     * An item's priority in the planner's words: none when it holds no option or the tracker keeps
     * no priority, and none, warned, for an option that stands for no word.
     */
    private static @Nullable String priority(
            final ItemView item, final PriorityOptions options, final List<Warning> found) {
        final String option = item.fields().getOrDefault(FieldNames.PRIORITY, "");
        if (option.isEmpty() || options.words().isEmpty()) {
            return null;
        }
        final String priority = options.read(option);
        if (priority == null) {
            found.add(Warning.unknownPriority());
        }
        return priority;
    }

    /** The largest whole number a tracker's number field holds exactly. */
    static final double MOST_WHOLE = 9_007_199_254_740_991d;

    /**
     * An item's number field within its bounds, or null when it is empty; any other value is
     * warned, naming the field, and read as none, so no figure overflows a sum.
     */
    private static @Nullable Double figure(
            final ItemView item, final String field, final List<Warning> found) {
        final String given = item.fields().getOrDefault(field, "").strip();
        if (given.isEmpty()) {
            return null;
        }
        final Double value = bounded(field, given);
        if (value == null) {
            found.add(Warning.unreadableNumber(field));
        }
        return value;
    }

    /**
     * A number field's value when it lies within the field's bounds, or null: no number, or one out
     * of range. The one rule the board reads by and a stage's save adds by.
     *
     * @param field the field's name
     * @param given the field's value as the tracker holds it, not empty
     * @return the value, or null when it is none in range
     */
    public static @Nullable Double bounded(final String field, final String given) {
        try {
            final double value = Double.parseDouble(given);
            return inBounds(field, value) ? value : null;
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    /**
     * Whether a value lies within a number field's bounds: an estimate from 1 minute, minutes from
     * 0, each up to its most; tokens and stages whole, from 0.
     *
     * @param field the field's name
     * @param value the value
     * @return true when the board reads it
     */
    public static boolean inBounds(final String field, final double value) {
        return switch (field) {
            case FieldNames.ESTIMATE -> value >= 1 && value <= Fields.MOST_ESTIMATE;
            case FieldNames.MINUTES, FieldNames.VM_MINUTES -> value >= 0 && value <= MOST_TAKEN;
            case FieldNames.TOKENS, FieldNames.STAGES ->
                    value >= 0 && value <= MOST_WHOLE && value == Math.rint(value);
            default -> false;
        };
    }

    /** The story's own Status field, empty when it has none. */
    private static @Nullable String statusOf(final ItemView item) {
        final String status = item.fields().getOrDefault(FieldNames.STATUS, "");
        return status.isEmpty() ? null : status;
    }

    private static Story story(
            final String id,
            final ItemView item,
            final Around around,
            final Set<String> pastPage,
            final StoryStates states,
            final Workflow workflow,
            final PriorityOptions options,
            final @Nullable String tracker,
            final Set<String> outside) {
        final List<String> own = new ArrayList<>();
        final List<Warning> warnings = new ArrayList<>();
        boolean whole = true;
        if (item.parentIssueId() != null) {
            warnings.add(Warning.storyUnderIssue());
        }
        for (final String subIssueId : item.subIssueIds()) {
            final String subId = around.idOf(subIssueId);
            if (subId != null && (around.placed(subId) != null || around.twiceIssue(subId))) {
                if (!own.contains(subId)) {
                    own.add(subId);
                }
            } else {
                if (subId == null) {
                    if (!warnings.contains(Warning.issueOutsideProject())) {
                        warnings.add(Warning.issueOutsideProject());
                    }
                    outside.add(subIssueId);
                }
                whole = false;
            }
        }
        String also;
        String body = item.body();
        try {
            also = BodySections.read(body).section(ALSO_NEEDS).orElse("");
        } catch (final IllegalArgumentException e) {
            warnings.add(Warning.bodyTooLong(tracker));
            also = "";
            body = "";
            whole = false;
        }
        for (final String line : also.lines().map(String::strip).toList()) {
            if (line.isEmpty()) {
                continue;
            }
            final Matcher matcher = REFERENCE.matcher(line);
            final String neededId = matcher.matches() ? around.named(matcher.group(1)) : null;
            if (neededId != null && around.placed(neededId) != null) {
                if (!own.contains(neededId)) {
                    own.add(neededId);
                }
            } else {
                // The line is a person's words, so the warning does not repeat it.
                if (!warnings.contains(Warning.alsoNeedsNotOnBoard())) {
                    warnings.add(Warning.alsoNeedsNotOnBoard());
                }
                whole = false;
            }
        }
        final String state;
        @Nullable Instant closedAt = null;
        if (pastPage.contains(item.itemId())) {
            warnings.add(Warning.pastOnePage());
            whole = false;
        }
        for (final String part : own) {
            final Issue issue = around.placed(part);
            if (issue != null && issue.warnings().contains(Warning.pastOnePage())) {
                // An issue of it read in part may have parts the story misses.
                whole = false;
            }
        }
        if (!item.open()) {
            // A story ends by being closed; the day its test passed is the day it closed.
            state = closedState(item.stateReason(), workflow);
            if (!workflow.closed().isEmpty() && state.equals(workflow.closed().get(0))) {
                closedAt = item.closedAt();
            }
        } else {
            final List<Issue> heldIssues =
                    own.stream().map(around::placed).filter(Objects::nonNull).toList();
            final List<String> held = heldIssues.stream().map(Issue::state).toList();
            // Only an issue in a state of the workflow tells the story's.
            final List<String> known = held.stream().filter(workflow.states()::contains).toList();
            final boolean inDoubt = known.size() < held.size();
            if (inDoubt && known.stream().allMatch(workflow.closed()::contains)) {
                // Its issues give no state the workflow knows, or only closed ones while another
                // stands outside the workflow, which counts as open: the first state, told, as
                // every store says it; a story in no state offers no move.
                state = workflow.ownState(statusOf(item), false, warnings);
            } else {
                final String followed = states.storyState(known);
                if (followed == null && states.fault().isPresent()) {
                    // No rule: the board names its fault, and the story gets no guessed state.
                    state = "";
                    warnings.add(Warning.noState());
                } else {
                    // With no issue left the story stands in its own state when that comes before
                    // building, as a move of it writes, else in the workflow's first state. A
                    // story whose issue list is not whole, or that names an issue the board
                    // lacks, has one left for all the board knows, as Board.noIssueLeft says: it
                    // keeps the first state and is told.
                    if (followed != null) {
                        state = followed;
                    } else {
                        state =
                                workflow.ownState(
                                        statusOf(item),
                                        whole && heldIssues.size() == own.size(),
                                        warnings);
                    }
                }
                if (followed != null) {
                    states.behind(followed, heldIssues.stream().map(Issue::id).toList(), held)
                            .ifPresent(warnings::add);
                }
            }
        }
        String priority = priority(item, options, warnings);
        if (priority == null) {
            // A story sorts by its priority, so one without is told; an issue need have none.
            // Where the tracker keeps no priority, there is none to set.
            if (!options.words().isEmpty()
                    && item.fields().getOrDefault(FieldNames.PRIORITY, "").isEmpty()) {
                warnings.add(Warning.noPriority());
            }
            priority = "Medium";
        }
        final String size = choice(item, FieldNames.SIZE, SIZES, Warning.unknownSize(), warnings);
        return new Story(
                id,
                item.title(),
                state,
                priority,
                size,
                own,
                body,
                item.link(),
                whole,
                closedAt,
                warnings,
                ItemVersions.of(item),
                labels(item),
                item.created(),
                item.names());
    }

    /**
     * An item's labels as the board shows them, in the tracker's order: one that breaks a label's
     * name, or one named again, is left out, as are any past the most an item carries. A label left
     * out is never written, so it stays on the tracker.
     */
    private static List<String> labels(final ItemView item) {
        return item.labels().stream()
                .filter(TopicLabels::wellFormed)
                .distinct()
                .limit(TopicLabels.MOST)
                .toList();
    }

    /**
     * Gives each sub-issue its parent's worker and the higher of the two risks, as a part is
     * worked.
     */
    private static void workedAsParents(final Map<String, Issue> issues) {
        for (final Map.Entry<String, Issue> entry : issues.entrySet()) {
            final Issue issue = entry.getValue();
            final Issue parent = issue.parent() == null ? null : issues.get(issue.parent());
            if (parent == null) {
                continue;
            }
            entry.setValue(
                    issue.withWorkerAndRisk(
                            parent.worker(), Risk.highest(List.of(issue.risk(), parent.risk()))));
        }
    }

    /**
     * Cuts the parent of every issue whose parents lead back to it, which the tracker itself
     * refuses but a race may leave; each is warned and stands without a parent.
     */
    private static void cutCycles(final Map<String, Issue> issues) {
        final List<String> circle = new ArrayList<>();
        for (final Issue issue : issues.values()) {
            final Set<String> seen = new HashSet<>();
            Issue at = issue.parent() == null ? null : issues.get(issue.parent());
            while (at != null && seen.add(at.id())) {
                if (at.id().equals(issue.id())) {
                    circle.add(issue.id());
                    break;
                }
                at = at.parent() == null ? null : issues.get(at.parent());
            }
        }
        for (final String id : circle) {
            final Issue issue = Objects.requireNonNull(issues.get(id));
            issues.put(
                    id, relinked(issue, null, issue.blockedBy(), List.of(Warning.parentCircle())));
        }
    }

    /**
     * Cuts the parent of every sub-issue of a sub-issue, which the board cannot hold: a Porelo
     * sub-issue's parent stands under a story, never under another issue. Each is found before any
     * is cut, so the order the items come in changes nothing.
     */
    private static void cutSubSubIssues(final Map<String, Issue> issues) {
        final List<String> deep = new ArrayList<>();
        for (final Issue issue : issues.values()) {
            final Issue parent = issue.parent() == null ? null : issues.get(issue.parent());
            if (parent != null && parent.parent() != null) {
                deep.add(issue.id());
            }
        }
        for (final String id : deep) {
            final Issue issue = Objects.requireNonNull(issues.get(id));
            issues.put(
                    id,
                    relinked(
                            issue, null, issue.blockedBy(), List.of(Warning.subIssueOfSubIssue())));
        }
    }

    /**
     * Cuts each link of a board issue to an issue the board does not place - one of the project's
     * items the board does not show, such as an archived one, or one whose id names two items - and
     * warns it.
     *
     * @param issues the board's issues, changed in place
     * @param gone whether the board does not place the issue of an id
     */
    private static void cutDangling(
            final Map<String, Issue> issues, final java.util.function.Predicate<String> gone) {
        for (final Issue issue : List.copyOf(issues.values())) {
            issues.put(issue.id(), cutDangling(issue, gone));
        }
    }

    /** The issue without its links to issues the board does not place, warned when any is cut. */
    private static Issue cutDangling(
            final Issue issue, final java.util.function.Predicate<String> gone) {
        final boolean parentGone = issue.parent() != null && gone.test(issue.parent());
        final List<String> blockers = issue.blockedBy().stream().filter(gone.negate()).toList();
        if (!parentGone && blockers.size() == issue.blockedBy().size()) {
            return issue;
        }
        return relinked(
                issue,
                parentGone ? null : issue.parent(),
                blockers,
                List.of(Warning.dependsOnUnplaced()));
    }

    /** The issue warned when its state is none of the workflow's, so the board takes the state. */
    private static Issue outsideWorkflow(final Issue issue, final Workflow workflow) {
        return workflow.states().contains(issue.state())
                ? issue
                : relinked(
                        issue,
                        issue.parent(),
                        issue.blockedBy(),
                        List.of(Warning.stateOutsideWorkflow()));
    }

    /**
     * The closed state an item the tracker has closed stands in, by the reason it was closed for:
     * the workflow's first closed state for one completed or closed for no reason, its second for
     * one not planned. A workflow without a closed state cannot place it.
     *
     * @param reason why the tracker closed it, or null
     * @param workflow the project's workflow
     * @return the state
     */
    static String closedState(final @Nullable String reason, final Workflow workflow) {
        final List<String> closed = workflow.closed();
        if (closed.isEmpty()) {
            return "Closed";
        }
        return rejecting(reason) && closed.size() > 1 ? closed.get(1) : closed.get(0);
    }

    /**
     * Whether an item was closed for a reason that reads as a rejection.
     *
     * @param reason why it was closed, or null
     * @return true for one not planned
     */
    public static boolean rejecting(final @Nullable String reason) {
        return NOT_PLANNED.equals(reason);
    }

    /** An option the planner knows, or null: an unknown one is warned with {@code unknown}. */
    private static @Nullable String choice(
            final ItemView item,
            final String field,
            final List<String> allowed,
            final Warning unknown,
            final List<Warning> found) {
        final String value = item.fields().getOrDefault(field, "");
        if (value.isEmpty()) {
            return null;
        }
        if (!allowed.contains(value)) {
            found.add(unknown);
            return null;
        }
        return value;
    }

    /** The Worker the item names, an agent when it names none, or null for one unknown. */
    private static @Nullable Worker workerOf(final ItemView item) {
        final String value = item.fields().getOrDefault(FieldNames.WORKER, "");
        return switch (value) {
            case "", "Agent" -> Worker.AGENT;
            case "Manual" -> Worker.MANUAL;
            default -> null;
        };
    }

    private static String worker(final Worker worker) {
        return worker == Worker.MANUAL ? "Manual" : "Agent";
    }

    /** The Risk the item names, ordinary when it names none, or null for one unknown. */
    private static @Nullable Risk riskOf(final ItemView item) {
        final String value = item.fields().getOrDefault(FieldNames.RISK, "");
        if (value.isEmpty()) {
            return Risk.ORDINARY;
        }
        try {
            return Risk.of(value);
        } catch (final IllegalArgumentException e) {
            return null;
        }
    }

    private static Comparator<ItemView> byPriorityThenRank(final PriorityOptions options) {
        return Comparator.<ItemView>comparingInt(item -> priorityIndex(item, options))
                .thenComparingInt(IssueMapping::rankOf)
                .thenComparing(item -> item.names().sortKey())
                .thenComparing(ItemView::issueId);
    }

    private static int priorityIndex(final ItemView item, final PriorityOptions options) {
        final int index =
                Story.PRIORITIES.indexOf(
                        Objects.requireNonNullElse(
                                options.read(item.fields().get(FieldNames.PRIORITY)), ""));
        return index < 0 ? Story.PRIORITIES.indexOf("Medium") : index;
    }

    /**
     * A rank as the tracker's number field holds it, which may carry a fraction; an unreadable one
     * sorts last.
     */
    private static int rankOf(final ItemView item) {
        final String value = item.fields().get(FieldNames.RANK);
        if (value == null) {
            return MOST_RANK + 1;
        }
        try {
            final double rank = Double.parseDouble(value);
            return Double.isFinite(rank) && rank >= 1 && rank <= MOST_RANK
                    ? (int) rank
                    : MOST_RANK + 1;
        } catch (final NumberFormatException e) {
            return MOST_RANK + 1;
        }
    }

    /**
     * Answers an item's id, as its tracker gives it.
     *
     * @param item the item
     * @return the id, or null for one outside the bound of an id
     */
    public static @Nullable String idOf(final ItemView item) {
        final String id = item.issueId();
        return Ids.isIssue(id) ? id : null;
    }

    /**
     * Whether an item is a story: an issue of the issue type {@link #STORY_TYPE}.
     *
     * @param item the item, or null
     * @return true for a story
     */
    public static boolean isStory(final @Nullable ItemView item) {
        return item != null && STORY_TYPE.equals(item.issueType());
    }

    /**
     * Why no stage result is written into an issue's body, and what a person must repair; empty
     * when it can be written. A body too long is refused when it is written.
     */
    private static java.util.Optional<String> unclearBody(final ItemView item) {
        final java.util.Optional<String> repair;
        try {
            repair = BodySections.read(item.body()).ambiguity();
        } catch (final IllegalArgumentException e) {
            return java.util.Optional.empty();
        }
        return repair.map(
                what ->
                        " has a body whose sections are unclear, so no stage result is written"
                                + " into it; repair: "
                                + what);
    }

    /** Names an item by its id alone, never its title or body. */
    private static String where(final ItemView item) {
        return Ids.isIssue(item.issueId()) ? "Item " + item.issueId() : "An item";
    }
}
