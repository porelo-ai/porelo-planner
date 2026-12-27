package org.fuin.porelo.planner.store.tracker;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ItemList;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;

/**
 * A board's items as the tracker gave them, by their ids in the tracker's order, held so that a
 * change of a few of them is laid onto the board without mapping it whole again.
 *
 * <p>Beside the items it keeps each one's view, each story's and issue's place in the board's
 * order, the sum of the items' digests the revision is made of, and the board's links as the whole
 * mapping found them: which item holds which issue, which ids the board places once, which stories
 * hold which issues, which issues wait on which blockers off the board. A change that keeps every
 * link maps only the items changed, the sub-issues of an issue whose worker or risk changed (found
 * by their own parent link, so those past the parent's first page of sub-issues too), the issues
 * waiting on a blocker whose state changed and the stories holding any of them; every other story
 * and issue stays as it was, in lists that share all but a path with the board before. A change of
 * a link, an item put on or taken off the board, or anything else the links do not tell is mapped
 * whole again.
 */
final class LaidItems extends AbstractMap<String, BoardModel.ProjectItem> {

    /**
     * What a whole mapping read and gave, for the items laid beside its board.
     *
     * @param config what the items were read with
     * @param fieldNames the fields' names by their ids
     * @param states the rule the stories' states were derived by
     * @param items the items by their ids, in the tracker's order
     * @param positioned each item's view in the items' order, null for one the board leaves out
     * @param overflowing the ids of the items read past one page
     * @param storyPlaces each story's place in the board's order, in the stories' order
     * @param issuePlaces each issue's place in the board's order, in the issues' order
     * @param waits the blockers that are no items of the board, by their node ids
     * @param parents the parents that are no items of the board, by their node ids, each with
     *     whether it is archived
     */
    record Whole(
            ProjectConfig config,
            Map<String, String> fieldNames,
            StoryStates states,
            Map<String, BoardModel.ProjectItem> items,
            List<@Nullable ItemView> positioned,
            Set<String> overflowing,
            List<IssueMapping.Place> storyPlaces,
            List<IssueMapping.Place> issuePlaces,
            Map<String, Waited> waits,
            Map<String, Boolean> parents) {}

    private final Shape shape;

    private final ItemList<BoardModel.ProjectItem> raw;

    private final ItemList<@Nullable ItemView> views;

    private final ItemList<IssueMapping.Place> storyPlaces;

    private final ItemList<IssueMapping.Place> issuePlaces;

    private final long[] sum;

    private final byte[] rest;

    private final Board board;

    private final Map<String, Waited> waits;

    private final List<Snapshot.Unlisted> repositoryIssues;

    private final List<String> fieldFaults;

    private final ViewsById byId;

    private LaidItems(
            final Shape shape,
            final ItemList<BoardModel.ProjectItem> raw,
            final ItemList<@Nullable ItemView> views,
            final ItemList<IssueMapping.Place> storyPlaces,
            final ItemList<IssueMapping.Place> issuePlaces,
            final long[] sum,
            final byte[] rest,
            final Board board,
            final Map<String, Waited> waits,
            final List<Snapshot.Unlisted> repositoryIssues,
            final List<String> fieldFaults) {
        this.shape = shape;
        this.raw = raw;
        this.views = views;
        this.storyPlaces = storyPlaces;
        this.issuePlaces = issuePlaces;
        this.sum = sum;
        this.rest = rest;
        this.board = board;
        this.waits = waits;
        this.repositoryIssues = repositoryIssues;
        this.fieldFaults = fieldFaults;
        this.byId = new ViewsById(shape, views);
    }

    /**
     * The items of a board mapped whole, with what lays a change onto it.
     *
     * @param whole what the mapping read and gave
     * @param board the board it gave
     * @param rest the digest of the board's parts but its items
     * @param sum the sum of the items' digests
     * @param repositoryIssues the open issues of the repositories it was mapped with
     * @param fieldFaults the faults of the project's fields it was mapped with
     * @return the items
     */
    static LaidItems whole(
            final Whole whole,
            final Board board,
            final byte[] rest,
            final long[] sum,
            final List<Snapshot.Unlisted> repositoryIssues,
            final List<String> fieldFaults) {
        final Shape shape = new Shape(whole, board, repositoryIssues);
        return new LaidItems(
                shape,
                ItemList.of(whole.items().values()),
                ItemList.of(whole.positioned()),
                ItemList.of(whole.storyPlaces()),
                ItemList.of(whole.issuePlaces()),
                sum.clone(),
                rest,
                board,
                Collections.unmodifiableMap(new LinkedHashMap<>(whole.waits())),
                repositoryIssues,
                fieldFaults);
    }

    /** The views of the items by their ids, as the snapshot holds them. */
    Map<String, ItemView> byId() {
        return byId;
    }

    /** The faults of the project's fields the board was mapped with. */
    List<String> fieldFaults() {
        return fieldFaults;
    }

    /**
     * Lays a delta of items read by name onto the board held, mapping only what it changes; none
     * when the board held was not mapped with its items laid, or when the delta changes a link of
     * the board or whether a parent off it is archived, puts an item on it or takes one off, so it
     * is mapped whole.
     *
     * @param newest the board held
     * @param delta what was read
     * @param states derives a story's state from its issues' when its {@code Status} is empty
     * @return the board with the delta laid on, or null when it must be mapped whole
     */
    static @Nullable Snapshot relaid(
            final Snapshot newest, final Reread delta, final StoryStates states) {
        if (!(newest.raw() instanceof LaidItems laid) || newest.items() != laid.byId) {
            return null;
        }
        try {
            return laid.relay(newest, delta, states);
        } catch (final NotLocal e) {
            return null;
        }
    }

    private @Nullable Snapshot relay(
            final Snapshot newest, final Reread delta, final StoryStates states) {
        if (newest.board() != board
                || newest.config() != shape.config
                || states.rule() != shape.rule
                || !shape.laid
                || newest.fieldFaults() != fieldFaults
                || newest.unlisted() != repositoryIssues
                || !newest.fieldNames().equals(shape.fieldNames)
                || !newest.waits().equals(waits)
                || !newest.parents().equals(shape.parents)
                || !delta.parents().onto(shape.parents).equals(shape.parents)
                || !(board.stories() instanceof ItemList<Story> stories)
                || !(board.issues() instanceof ItemList<Issue> issues)) {
            return null;
        }
        // The items the delta replaces, each kept in its place; one taken off or put on is not.
        final Map<Integer, BoardModel.ProjectItem> changed = new TreeMap<>();
        for (final String issueId : delta.issues()) {
            final Integer at = shape.byIssue.get(issueId);
            if (at == null) {
                continue;
            }
            final BoardModel.ProjectItem fresh = delta.put().get(shape.keys.get(at));
            if (fresh == null) {
                return null;
            }
            changed.put(at, BoardMapping.archived(fresh, delta));
        }
        for (final String key : delta.put().keySet()) {
            if (!shape.index.containsKey(key)) {
                return null;
            }
        }
        // A wait read again keeps its place among the waits; a new one is not.
        Map<String, Waited> nowWaits = waits;
        final Set<String> changedWaits = new LinkedHashSet<>();
        for (final Map.Entry<String, Waited> wait : delta.waits().entrySet()) {
            final Waited held = waits.get(wait.getKey());
            if (held == null) {
                return null;
            }
            if (!held.equals(wait.getValue())) {
                changedWaits.add(wait.getKey());
            }
        }
        if (!changedWaits.isEmpty()) {
            final Map<String, Waited> read = new LinkedHashMap<>(waits);
            changedWaits.forEach(id -> read.put(id, delta.waits().get(id)));
            nowWaits = Collections.unmodifiableMap(read);
        }
        ItemList<BoardModel.ProjectItem> nowRaw = raw;
        ItemList<@Nullable ItemView> nowViews = views;
        final long[] nowSum = sum.clone();
        final Set<Integer> issuesAgain = new LinkedHashSet<>();
        final Set<Integer> storiesAgain = new LinkedHashSet<>();
        final List<String> faults = new ArrayList<>();
        final Set<String> overflowing = new HashSet<>();
        for (final Map.Entry<Integer, BoardModel.ProjectItem> each : changed.entrySet()) {
            final int at = each.getKey();
            final BoardModel.ProjectItem fresh = each.getValue();
            final ItemView before = views.get(at);
            final ItemView after =
                    BoardMapping.view(fresh, shape.config, shape.fieldNames, faults, overflowing);
            if (before == null
                    || after == null
                    || !faults.isEmpty()
                    || !sameLinks(before, after)
                    || overflowing.contains(fresh.id()) != shape.overflowing.contains(fresh.id())
                    || !Objects.equals(shape.candidates.get(after.issueId()), at)
                    || after.archived()
                    || shape.twice.contains(after.issueId())) {
                return null;
            }
            overflowing.clear();
            BoardMapping.minus(nowSum, BoardMapping.digest(raw.get(at), shape.fieldNames));
            BoardMapping.plus(nowSum, BoardMapping.digest(fresh, shape.fieldNames));
            nowRaw = nowRaw.with(at, fresh);
            nowViews = nowViews.with(at, after);
            if (IssueMapping.isStoryOf(shape.mapping, after)) {
                storiesAgain.add(at);
            } else {
                // A body whose sections turn clear or unclear changes the board's faults.
                if (!IssueMapping.bodyFault(before).equals(IssueMapping.bodyFault(after))) {
                    return null;
                }
                issuesAgain.add(at);
            }
        }
        for (final String wait : changedWaits) {
            for (final int at : shape.waitedBy.getOrDefault(wait, List.of())) {
                final ItemView view = Objects.requireNonNull(nowViews.get(at));
                if (shape.twice.contains(view.issueId())) {
                    return null;
                }
                issuesAgain.add(at);
            }
        }
        final Relay relay = new Relay(nowRaw, nowViews, nowWaits);
        for (final int at : issuesAgain) {
            relay.again(at);
        }
        // A sub-issue is worked as its parent is: one whose worker or risk changed gives them on.
        // The sub-issues are found by their own parent link, as a whole mapping finds them, never
        // by the parent's list of them, which holds one page alone.
        final Set<Integer> children = new LinkedHashSet<>();
        for (final int at : issuesAgain) {
            final ItemView view = Objects.requireNonNull(nowViews.get(at));
            final String id = Objects.requireNonNull(IssueMapping.idOf(view));
            final Issue was = relay.held(at);
            final Issue now = Objects.requireNonNull(relay.overlay.get(id));
            if (was.worker() == now.worker() && was.risk() == now.risk()) {
                continue;
            }
            for (final int child : shape.subIssuesOf.getOrDefault(id, List.of())) {
                final ItemView childView = Objects.requireNonNull(nowViews.get(child));
                final Issue placed =
                        relay.placed(Objects.requireNonNull(IssueMapping.idOf(childView)));
                if (placed == null || !id.equals(placed.parent())) {
                    return null;
                }
                children.add(child);
            }
        }
        for (final int at : children) {
            relay.again(at);
        }
        issuesAgain.addAll(children);
        // A story follows its issues: each holding one mapped again is mapped again.
        for (final String id : relay.overlay.keySet()) {
            if (shape.heldByTwice.contains(id)) {
                return null;
            }
            storiesAgain.addAll(shape.storiesOf.getOrDefault(id, List.of()));
        }
        ItemList<Issue> nowIssues = issues;
        ItemList<IssueMapping.Place> nowIssuePlaces = issuePlaces;
        for (final int at : issuesAgain) {
            final ItemView view = Objects.requireNonNull(nowViews.get(at));
            final Issue issue =
                    Objects.requireNonNull(
                            relay.overlay.get(Objects.requireNonNull(IssueMapping.idOf(view))));
            final IssueMapping.Place from =
                    IssueMapping.placeOf(
                            Objects.requireNonNull(views.get(at)), shape.config.options());
            final IssueMapping.Place to = IssueMapping.placeOf(view, shape.config.options());
            final int found = find(nowIssuePlaces, from);
            if (found < 0 || !nowIssues.get(found).id().equals(issue.id())) {
                return null;
            }
            if (from.equals(to)) {
                nowIssues = nowIssues.with(found, issue);
            } else {
                nowIssues = nowIssues.without(found);
                nowIssuePlaces = nowIssuePlaces.without(found);
                final int into = lowerBound(nowIssuePlaces, to);
                nowIssues = nowIssues.inserted(into, issue);
                nowIssuePlaces = nowIssuePlaces.inserted(into, to);
            }
        }
        ItemList<Story> nowStories = stories;
        ItemList<IssueMapping.Place> nowStoryPlaces = storyPlaces;
        for (final int at : storiesAgain) {
            final ItemView view = Objects.requireNonNull(nowViews.get(at));
            final IssueMapping.Place from =
                    IssueMapping.placeOf(
                            Objects.requireNonNull(views.get(at)), shape.config.options());
            final IssueMapping.Place to = IssueMapping.placeOf(view, shape.config.options());
            final int found = find(nowStoryPlaces, from);
            final String id = Objects.requireNonNull(IssueMapping.idOf(view));
            if (found < 0 || !nowStories.get(found).id().equals(id)) {
                return null;
            }
            final Story before = nowStories.get(found);
            Story story =
                    IssueMapping.storyAgain(view, shape.mapping, shape.overflowing, states, relay);
            // A story that holds other issues now changes which stories hold an issue.
            if (!story.issues().equals(before.issues())) {
                return null;
            }
            final String version = nowRaw.get(at).version();
            if (version != null) {
                story = story.withVersion(new Version(version));
            }
            if (from.equals(to)) {
                nowStories = nowStories.with(found, story);
            } else {
                nowStories = nowStories.without(found);
                nowStoryPlaces = nowStoryPlaces.without(found);
                final int into = lowerBound(nowStoryPlaces, to);
                nowStories = nowStories.inserted(into, story);
                nowStoryPlaces = nowStoryPlaces.inserted(into, to);
            }
        }
        final byte[] nowRest =
                changedWaits.isEmpty()
                        ? rest
                        : BoardMapping.rest(
                                shape.config.shape(),
                                board.faults(),
                                nowWaits,
                                shape.parents,
                                board.unlisted());
        final Board nowBoard =
                new Board(
                        BoardMapping.revision(nowRest, shape.keys.size(), nowSum),
                        board.workflow(),
                        nowStories,
                        nowIssues,
                        board.repositories(),
                        board.faults(),
                        board.tracked(),
                        board.unlisted(),
                        List.of(),
                        board.takes());
        final LaidItems now =
                new LaidItems(
                        shape,
                        nowRaw,
                        nowViews,
                        nowStoryPlaces,
                        nowIssuePlaces,
                        nowSum,
                        nowRest,
                        nowBoard,
                        nowWaits,
                        repositoryIssues,
                        fieldFaults);
        // The tokens of the reads the board was laid on: older than what is laid, never newer.
        return new Snapshot(
                nowBoard,
                now.byId,
                shape.config,
                now,
                fieldFaults,
                newest.fieldNames(),
                newest.restFieldIds(),
                nowWaits,
                shape.parents,
                repositoryIssues,
                newest.tokens());
    }

    /**
     * Whether two views of one item have the same links: the same item, issue, repository, names,
     * type, archived state, parent, sub-issues and blockers, so every other item maps as before.
     */
    private static boolean sameLinks(final ItemView before, final ItemView after) {
        return before.itemId().equals(after.itemId())
                && before.issueId().equals(after.issueId())
                && before.repository().equals(after.repository())
                && before.names().equals(after.names())
                && before.archived() == after.archived()
                && Objects.equals(before.issueType(), after.issueType())
                && Objects.equals(before.parentIssueId(), after.parentIssueId())
                && before.subIssueIds().equals(after.subIssueIds())
                && before.blockedByIds().equals(after.blockedByIds())
                && before.blockers().equals(after.blockers())
                && before.unseenBlockers() == after.unseenBlockers()
                && before.link().equals(after.link());
    }

    /** The index of a place in places in the board's order, or -1 when it holds none. */
    private static int find(final List<IssueMapping.Place> places, final IssueMapping.Place place) {
        final int at = lowerBound(places, place);
        return at < places.size() && places.get(at).equals(place) ? at : -1;
    }

    /** The first index whose place does not come before the one given. */
    private static int lowerBound(
            final List<IssueMapping.Place> places, final IssueMapping.Place place) {
        int low = 0;
        int high = places.size();
        while (low < high) {
            final int middle = (low + high) >>> 1;
            if (places.get(middle).compareTo(place) < 0) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    @Override
    public int size() {
        return shape.keys.size();
    }

    @Override
    public boolean containsKey(final Object key) {
        return shape.index.containsKey(key);
    }

    @Override
    public BoardModel.@Nullable ProjectItem get(final Object key) {
        final Integer at = shape.index.get(key);
        return at == null ? null : raw.get(at);
    }

    @Override
    public Set<Map.Entry<String, BoardModel.ProjectItem>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public int size() {
                return shape.keys.size();
            }

            @Override
            public Iterator<Map.Entry<String, BoardModel.ProjectItem>> iterator() {
                final Iterator<String> keys = shape.keys.iterator();
                final Iterator<BoardModel.ProjectItem> items = raw.iterator();
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return keys.hasNext();
                    }

                    @Override
                    public Map.Entry<String, BoardModel.ProjectItem> next() {
                        return new AbstractMap.SimpleImmutableEntry<>(keys.next(), items.next());
                    }
                };
            }
        };
    }

    /** A change that cannot be laid on alone, found while mapping it. */
    private static final class NotLocal extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private NotLocal() {
            super(null, null, false, false);
        }
    }

    /**
     * The board around the items mapped again: the views as they stand after the change, and the
     * issues mapped again over those of the board before.
     */
    private final class Relay implements IssueMapping.Around {

        private final ItemList<BoardModel.ProjectItem> nowRaw;

        private final ItemList<@Nullable ItemView> nowViews;

        private final Map<String, Waited> nowWaits;

        private final Map<String, Issue> overlay = new HashMap<>();

        private Relay(
                final ItemList<BoardModel.ProjectItem> nowRaw,
                final ItemList<@Nullable ItemView> nowViews,
                final Map<String, Waited> nowWaits) {
            this.nowRaw = nowRaw;
            this.nowViews = nowViews;
            this.nowWaits = nowWaits;
        }

        /** Maps the issue of the item at a place again, over what was mapped before. */
        private void again(final int at) {
            final ItemView view = Objects.requireNonNull(nowViews.get(at));
            Issue issue =
                    IssueMapping.issueAgain(
                            view,
                            shape.mapping,
                            shape.overflowing,
                            nowWaits,
                            shape.parents,
                            this,
                            held(at));
            final String version = nowRaw.get(at).version();
            if (version != null) {
                issue = issue.withVersion(new Version(version));
            }
            overlay.put(issue.id(), issue);
        }

        /** The issue of the item at a place as the board before holds it. */
        private Issue held(final int at) {
            final ItemView view = Objects.requireNonNull(views.get(at));
            final int found = find(issuePlaces, IssueMapping.placeOf(view, shape.config.options()));
            if (found < 0) {
                throw new NotLocal();
            }
            final Issue issue = board.issues().get(found);
            if (!issue.id().equals(IssueMapping.idOf(view))) {
                throw new NotLocal();
            }
            return issue;
        }

        @Override
        public @Nullable ItemView item(final String issueId) {
            final Integer at = shape.candidates.get(issueId);
            return at == null ? null : nowViews.get(at);
        }

        @Override
        public @Nullable String idOf(final String issueId) {
            final ItemView view = item(issueId);
            return view == null ? null : IssueMapping.idOf(view);
        }

        @Override
        public boolean twice(final String issueId) {
            return shape.twice.contains(issueId);
        }

        @Override
        public @Nullable String named(final String word) {
            return IssueMapping.named(shape.ids, word);
        }

        @Override
        public boolean twiceIssue(final String id) {
            return shape.twiceIssueIds.contains(id);
        }

        @Override
        public @Nullable Issue placed(final String id) {
            final Issue again = overlay.get(id);
            if (again != null) {
                return again;
            }
            final Integer at = shape.placedIssues.get(id);
            return at == null ? null : held(at);
        }
    }

    /**
     * The views of the items by the ids of their issues, a live item's over an archived one's of
     * the same id, in the order each id first comes.
     */
    static final class ViewsById extends AbstractMap<String, ItemView> {

        private final Shape shape;

        private final ItemList<@Nullable ItemView> views;

        private ViewsById(final Shape shape, final ItemList<@Nullable ItemView> views) {
            this.shape = shape;
            this.views = views;
        }

        @Override
        public int size() {
            return shape.byIdKeys.size();
        }

        @Override
        public boolean containsKey(final Object key) {
            return shape.byIdAt.containsKey(key);
        }

        @Override
        public @Nullable ItemView get(final Object key) {
            final Integer at = shape.byIdAt.get(key);
            return at == null ? null : views.get(at);
        }

        @Override
        public Set<Map.Entry<String, ItemView>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public int size() {
                    return shape.byIdKeys.size();
                }

                @Override
                public Iterator<Map.Entry<String, ItemView>> iterator() {
                    final Iterator<String> keys = shape.byIdKeys.iterator();
                    return new Iterator<>() {
                        @Override
                        public boolean hasNext() {
                            return keys.hasNext();
                        }

                        @Override
                        public Map.Entry<String, ItemView> next() {
                            final String key = keys.next();
                            return new AbstractMap.SimpleImmutableEntry<>(
                                    key,
                                    Objects.requireNonNull(
                                            views.get(
                                                    Objects.requireNonNull(
                                                            shape.byIdAt.get(key)))));
                        }
                    };
                }
            };
        }
    }

    /**
     * The board's links as a whole mapping found them, which a change that keeps them leaves as
     * they are: shared by every board laid on from that mapping.
     */
    private static final class Shape {

        private final ProjectConfig config;

        private final IssueMapping.Mapping mapping;

        private final Map<String, String> fieldNames;

        private final Object rule;

        /** The items' ids, in the tracker's order. */
        private final List<String> keys;

        /** Each item's place among them, by its id. */
        private final Map<String, Integer> index;

        /** The place of the item of each issue, by the issue's node id. */
        private final Map<String, Integer> byIssue = new HashMap<>();

        /** The place of each item of an issue the mapping knows, by the issue's node id. */
        private final Map<String, Integer> candidates = new HashMap<>();

        /** The node ids of live items whose id names another live item too. */
        private final Set<String> twice = new HashSet<>();

        /** The ids of the issues the board holds twice. */
        private final Set<String> twiceIssueIds = new HashSet<>();

        /** The ids of every item the mapping knows, archived ones included. */
        private final Set<String> ids = new HashSet<>();

        /** The place of the item of each issue the board places once, by its id. */
        private final Map<String, Integer> placedIssues = new HashMap<>();

        /** The place of the item of each story the board places once, by its id. */
        private final Map<String, Integer> placedStories = new HashMap<>();

        /** The places of the items of the stories that hold an issue, by the issue's id. */
        private final Map<String, List<Integer>> storiesOf = new HashMap<>();

        /** The ids of the issues a story the board holds twice holds. */
        private final Set<String> heldByTwice = new HashSet<>();

        /**
         * The places of the items of the issues the board places once whose parent is the issue of
         * an id, by that id, as the whole mapping linked them; no change laid on alone changes a
         * parent link.
         */
        private final Map<String, List<Integer>> subIssuesOf = new HashMap<>();

        /** The places of the items of the issues waiting on a blocker off the board, by its id. */
        private final Map<String, List<Integer>> waitedBy = new HashMap<>();

        /** The parents that are no items of the board, each with whether it is archived. */
        private final Map<String, Boolean> parents;

        private final Set<String> overflowing;

        /** The ids the snapshot holds views by, in its order. */
        private final List<String> byIdKeys;

        /** The place of the item whose view the snapshot holds, by the view's id. */
        private final Map<String, Integer> byIdAt = new HashMap<>();

        /**
         * Whether a change can be laid on alone at all: no issue on two items, the waits in the
         * order of the items that name them, and no open issue off the board whose node id is an
         * item's.
         */
        private final boolean laid;

        private Shape(
                final Whole whole,
                final Board board,
                final List<Snapshot.Unlisted> repositoryIssues) {
            this.config = whole.config();
            this.mapping = TrackerMapping.mapping(config);
            this.fieldNames = Collections.unmodifiableMap(new LinkedHashMap<>(whole.fieldNames()));
            this.rule = whole.states().rule();
            this.overflowing = Set.copyOf(whole.overflowing());
            this.parents = Map.copyOf(whole.parents());
            this.keys = List.copyOf(whole.items().keySet());
            final Map<String, Integer> at = new HashMap<>();
            boolean unique = true;
            int place = 0;
            for (final BoardModel.ProjectItem item : whole.items().values()) {
                at.put(item.id(), place);
                final BoardModel.BoardIssue issue = item.issue();
                if (issue != null && byIssue.put(issue.id(), place) != null) {
                    unique = false;
                }
                place++;
            }
            this.index = at;
            final List<@Nullable ItemView> positioned = whole.positioned();
            final Map<String, Integer> live = new HashMap<>();
            final List<String> names = config.names();
            for (int i = 0; i < positioned.size(); i++) {
                final ItemView view = positioned.get(i);
                final String id = view == null ? null : IssueMapping.idOf(view);
                if (view == null || id == null || !names.contains(view.repository())) {
                    continue;
                }
                candidates.put(view.issueId(), i);
                ids.add(id);
                if (!view.archived()) {
                    live.merge(id, 1, Integer::sum);
                }
            }
            for (final int i : candidates.values()) {
                final ItemView view = Objects.requireNonNull(positioned.get(i));
                if (view.archived()) {
                    continue;
                }
                final String id = Objects.requireNonNull(IssueMapping.idOf(view));
                final boolean story = IssueMapping.isStoryOf(mapping, view);
                if (live.getOrDefault(id, 0) > 1) {
                    twice.add(view.issueId());
                    if (!story) {
                        twiceIssueIds.add(id);
                    }
                } else if (story) {
                    placedStories.put(id, i);
                } else {
                    placedIssues.put(id, i);
                }
                if (!story) {
                    for (final String blocker : view.blockedByIds()) {
                        if (!candidates.containsKey(blocker)) {
                            waitedBy.computeIfAbsent(blocker, key -> new ArrayList<>()).add(i);
                        }
                    }
                }
            }
            for (final Issue issue : board.issues()) {
                final String parent = issue.parent();
                final Integer held = placedIssues.get(issue.id());
                if (parent != null && held != null) {
                    subIssuesOf.computeIfAbsent(parent, key -> new ArrayList<>()).add(held);
                }
            }
            for (final Story story : board.stories()) {
                final Integer held = placedStories.get(story.id());
                if (held == null
                        || story.warnings().stream()
                                .anyMatch(w -> w.kind().equals(Warning.ID_TWICE))) {
                    heldByTwice.addAll(story.issues());
                    continue;
                }
                for (final String issue : new LinkedHashSet<>(story.issues())) {
                    storiesOf.computeIfAbsent(issue, key -> new ArrayList<>()).add(held);
                }
            }
            final Map<String, Integer> first = new LinkedHashMap<>();
            for (int i = 0; i < positioned.size(); i++) {
                final ItemView view = positioned.get(i);
                final String id = view == null ? null : IssueMapping.idOf(view);
                if (view == null || id == null) {
                    continue;
                }
                final Integer before = first.get(id);
                // An archived item of an id a live item holds too never takes the live one's
                // writes.
                if (before == null
                        || Objects.requireNonNull(positioned.get(before)).archived()
                                && !view.archived()) {
                    first.put(id, i);
                }
            }
            this.byIdKeys = List.copyOf(first.keySet());
            byIdAt.putAll(first);
            final List<String> ordered = new ArrayList<>();
            for (final String id : BoardMapping.offBoard(whole.items(), config).keySet()) {
                if (whole.waits().containsKey(id)) {
                    ordered.add(id);
                }
            }
            boolean apart = true;
            for (final Snapshot.Unlisted issue : repositoryIssues) {
                if (index.containsKey(issue.nodeId())) {
                    apart = false;
                    break;
                }
            }
            this.laid = unique && apart && ordered.equals(new ArrayList<>(whole.waits().keySet()));
        }
    }
}
