package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.issues.api.view.IssueSet;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * What the window saw: the issues as the tracker gave them, by the planner's id for each. The
 * planner's own version of an item cannot name a tracker's parts, so the version a batch expects
 * comes from here.
 */
final class Seen {

    private final Map<String, Issue> byId;

    private final Map<IssueRef, String> idOf = new LinkedHashMap<>();

    private final Map<String, Set<Part>> filled;

    private final Map<IssueRef, String> confirmed;

    private final StoryFollows follows;

    private final Set<IssueRef> toRead = new java.util.LinkedHashSet<>();

    /**
     * Holds the issues seen.
     *
     * @param issues each issue the window saw, by the planner's id for it
     */
    Seen(final Map<String, Issue> issues) {
        this(issues, Map.of(), Map.of());
    }

    /**
     * Holds the issues seen, some laid with parts their version does not hold.
     *
     * @param issues each issue the window saw, by the planner's id for it
     * @param filled those laid with what a save wrote and the tracker's read did not carry, each as
     *     {@link MadeReads.Completed#key} names it, with the parts filled in
     * @param confirmed for each issue read again since a save made it, and found as that save left
     *     it, the version that save answered, which stands for the one held
     */
    Seen(
            final Map<String, Issue> issues,
            final Map<String, Set<Part>> filled,
            final Map<IssueRef, String> confirmed) {
        this(issues, filled, confirmed, new StoryFollows());
    }

    private Seen(
            final Map<String, Issue> issues,
            final Map<String, Set<Part>> filled,
            final Map<IssueRef, String> confirmed,
            final StoryFollows follows) {
        this.follows = follows;
        this.byId = new LinkedHashMap<>(issues);
        this.filled = Map.copyOf(filled);
        this.confirmed = Map.copyOf(confirmed);
        issues.forEach((id, issue) -> idOf.put(issue.ref(), id));
    }

    /**
     * Whether an issue seen shows parts its version does not hold: the save that made it filled
     * them in, since the tracker's read lacked them.
     *
     * @param issue the issue seen
     * @return true when its version lacks some
     */
    boolean filledIn(final Issue issue) {
        return !filledParts(issue).isEmpty();
    }

    /**
     * The parts an issue seen shows that its version does not hold.
     *
     * @param issue the issue seen
     * @return {@link Part.Own#ON_BOARD} for its place on the project, its column and its fields,
     *     and {@link Part.Own#PARENT} and {@link Part.Own#CHILDREN} each for itself; empty when its
     *     version holds all it shows
     */
    Set<Part> filledParts(final Issue issue) {
        return filled.getOrDefault(MadeReads.Completed.key(issue), Set.of());
    }

    /**
     * Notes that a write would guard a part filled in of an issue, which its version does not hold:
     * the issue is read by name before the write is sent.
     *
     * @param ref the issue
     */
    void readFirst(final IssueRef ref) {
        toRead.add(ref);
    }

    /**
     * The issues a write would guard a part filled in of.
     *
     * @return their references
     */
    Set<IssueRef> toRead() {
        return Set.copyOf(toRead);
    }

    /**
     * Whether the version the window was shown of an issue stands for the one held: the save that
     * made the issue answered it, and the issue was read since as that save left it; or only the
     * store's own writes of a story's Status stand between the two.
     *
     * @param ref the issue
     * @param shown the version the window was shown
     * @return true when it does
     */
    boolean confirmedAs(final IssueRef ref, final String shown) {
        final String id = idOf.get(ref);
        return shown.equals(confirmed.get(ref))
                || id != null
                        && follows.lead(id, shown, TrackerBoardReader.shown(issue(id).version()));
    }

    /**
     * The same, which takes the store's own writes of stories' Status for no change.
     *
     * @param stories those writes
     * @return what is seen with them
     */
    Seen following(final StoryFollows stories) {
        return new Seen(byId, filled, confirmed, stories);
    }

    /**
     * The same with some issues seen in another form, as a save's answer gave them.
     *
     * @param issues the issues, each seen already
     * @return what is seen with them
     */
    Seen with(final List<Issue> issues) {
        final Map<String, Issue> all = new LinkedHashMap<>(byId);
        for (final Issue issue : issues) {
            final String id = idOf.get(issue.ref());
            if (id != null) {
                all.put(id, issue);
            }
        }
        return new Seen(all, filled, confirmed, follows);
    }

    /**
     * The issues of an answer, each named by its own reference, which is the planner's id for an
     * issue it names by its id.
     *
     * @param set the answer of a read
     * @return what was seen
     */
    static Seen byReference(final IssueSet set) {
        final Map<String, Issue> named = new LinkedHashMap<>();
        set.issues().forEach((ref, issue) -> named.put(ref.value(), issue));
        return new Seen(named);
    }

    /**
     * Answers an issue seen.
     *
     * @param id the planner's id
     * @return the issue
     * @throws StoreException.NoSuchIssue if the window saw none by that id
     */
    Issue issue(final String id) {
        final Issue found = byId.get(id);
        if (found == null) {
            throw new StoreException.NoSuchIssue(id);
        }
        return found;
    }

    /**
     * Answers an issue seen, if any.
     *
     * @param id the planner's id
     * @return the issue, or null
     */
    @Nullable Issue find(final String id) {
        return byId.get(id);
    }

    /**
     * Answers the tracker's reference of an issue seen.
     *
     * @param id the planner's id
     * @return its reference
     * @throws StoreException.NoSuchIssue if the window saw none by that id
     */
    IssueRef ref(final String id) {
        return issue(id).ref();
    }

    /**
     * Answers the planner's id of a reference.
     *
     * @param ref the reference
     * @return the id, or null for an issue the window did not see
     */
    @Nullable String idOf(final IssueRef ref) {
        return idOf.get(ref);
    }

    /**
     * Answers the issues seen.
     *
     * @return the planner's ids
     */
    Set<String> ids() {
        return Set.copyOf(byId.keySet());
    }

    /**
     * Answers an issue's children seen, in their order.
     *
     * @param id the planner's id of the parent
     * @return the planner's ids of the children the window saw
     */
    List<String> childrenOf(final String id) {
        final List<String> children = new ArrayList<>();
        for (final IssueRef ref : issue(id).children()) {
            final String child = idOf.get(ref);
            if (child != null) {
                children.add(child);
            }
        }
        return children;
    }
}
