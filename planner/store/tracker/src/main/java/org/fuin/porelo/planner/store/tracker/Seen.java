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

    /**
     * Holds the issues seen.
     *
     * @param issues each issue the window saw, by the planner's id for it
     */
    Seen(final Map<String, Issue> issues) {
        this.byId = new LinkedHashMap<>(issues);
        issues.forEach((id, issue) -> idOf.put(issue.ref(), id));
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
