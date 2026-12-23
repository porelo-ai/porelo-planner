package org.fuin.porelo.planner.store.issues;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.fuin.porelo.planner.store.Version;

/**
 * The version of a project item as its tracker holds it: its own stored values, never when it was
 * last touched, so a comment or another item's change leaves it equal. The board read and the live
 * re-read before a write both give it from the same {@link ItemView}, so they agree.
 */
public final class ItemVersions {

    private ItemVersions() {}

    /**
     * The item's version over its project item id, its field values, its parent, sub-issues and
     * blockers with the count of blockers not seen and the tracker's counts of both, whether labels
     * or values lie past the page read, how many labels and values the tracker counts past it, its
     * labels, its issue type, whether it is open and why it closed, whether it is archived, its
     * title and its body.
     *
     * <p>Past a list's first page only its length is told: an entry swapped there for another
     * leaves the version equal.
     *
     * @param item the item as its tracker gave it
     * @return its version
     */
    public static Version of(final ItemView item) {
        final List<String> fields = new ArrayList<>();
        for (final Map.Entry<String, String> field : new TreeMap<>(item.fields()).entrySet()) {
            fields.add(field.getKey());
            fields.add(field.getValue());
        }
        return Version.of(
                "tracker-item",
                item.itemId(),
                fields,
                item.parentIssueId(),
                item.subIssueIds(),
                item.blockedByIds().stream().sorted().toList(),
                item.unseenBlockers(),
                // A list past its first page is told by the tracker's counts and whether more lie
                // past
                // the page, since the ids read are the first page's alone. The blocker count
                // repeats the unseen blockers while the list fits one page; past it they are none.
                item.subIssueCount(),
                item.blockerCount(),
                item.partial(),
                // Labels and values past their first page are told by the tracker's counts alone.
                item.unseenLabels(),
                item.unseenValues(),
                item.labels().stream().sorted().toList(),
                item.issueType(),
                item.open(),
                item.stateReason(),
                item.archived(),
                item.title(),
                item.body());
    }
}
