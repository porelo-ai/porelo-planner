package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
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

    private final Set<String> filled;

    private final Map<IssueRef, String> confirmed;

    private final Set<IssueRef> toRead = new java.util.LinkedHashSet<>();

    /**
     * Holds the issues seen.
     *
     * @param issues each issue the window saw, by the planner's id for it
     */
    Seen(final Map<String, Issue> issues) {
        this(issues, Set.of(), Map.of());
    }

    /**
     * Holds the issues seen, some laid with project values their version does not hold.
     *
     * @param issues each issue the window saw, by the planner's id for it
     * @param filled those laid with the place on the project, column or fields a save wrote, which
     *     the tracker's read did not carry, each as {@link MadeReads.Completed#key} names it
     * @param confirmed for each issue read again since it was filled in, and found as that save
     *     left it, the version the window was shown of it before, which stands for the one held
     */
    Seen(
            final Map<String, Issue> issues,
            final Set<String> filled,
            final Map<IssueRef, String> confirmed) {
        this.byId = new LinkedHashMap<>(issues);
        this.filled = Set.copyOf(filled);
        this.confirmed = Map.copyOf(confirmed);
        issues.forEach((id, issue) -> idOf.put(issue.ref(), id));
    }

    /**
     * Whether an issue seen shows project values its version does not hold: the save that made it
     * filled in its place on the project, column and fields, which the tracker's read lacked.
     *
     * @param issue the issue seen
     * @return true when its version holds none of them
     */
    boolean filledIn(final Issue issue) {
        return filled.contains(MadeReads.Completed.key(issue));
    }

    /**
     * Notes that a write would guard a column or field of an issue filled in, which its version
     * does not hold: the issue is read by name before the write is sent.
     *
     * @param ref the issue
     */
    void readFirst(final IssueRef ref) {
        toRead.add(ref);
    }

    /**
     * The issues filled in whose column or fields a write would guard.
     *
     * @return their references
     */
    Set<IssueRef> toRead() {
        return Set.copyOf(toRead);
    }

    /**
     * Whether the version the window was shown of an issue stands for the one held: the issue was
     * filled in under it and read since, as the save left it.
     *
     * @param ref the issue
     * @param shown the version the window was shown
     * @return true when it does
     */
    boolean confirmedAs(final IssueRef ref, final String shown) {
        return shown.equals(confirmed.get(ref));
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
        return new Seen(all, filled, confirmed);
    }

    /**
     * The issues of an answer, each named by its own reference, which is the planner's id for an
     * issue it names by its tracker reference.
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
