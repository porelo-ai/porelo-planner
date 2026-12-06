package org.fuin.porelo.planner.store.tracker;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;

/** The version of a project item as GitHub gives it in a read by the issue's id. */
final class LiveVersions {

    private LiveVersions() {}

    /**
     * The version of an item as GitHub gives it in a read by the issue's id right before a write,
     * mapped as the board read maps it. That read does not tell whether the item is archived, so
     * the held item's archived state is taken.
     *
     * @param now the item as the read gave it, with its issue
     * @param fieldNames the project's field names by their ids
     * @param held the item as the board holds it
     * @return its version, equal to the board's version of it while the item is unchanged
     */
    static Version of(
            final GitHubGraphQl.IssueOnBoard now,
            final Map<String, String> fieldNames,
            final ItemView held) {
        final GitHubGraphQl.BoardIssue issue = now.issue();
        final String reason = issue.stateReason();
        return ItemVersions.of(
                new ItemView(
                        Objects.requireNonNullElse(now.itemId(), ""),
                        issue.id(),
                        held.repository(),
                        issue.number(),
                        issue.title(),
                        Objects.requireNonNullElse(issue.body(), ""),
                        "OPEN".equals(issue.state()),
                        reason == null ? null : reason.toLowerCase(Locale.ROOT),
                        // The priority lies in the issue's own field, as the board read takes it.
                        ItemsBoardReader.values(now.values(), fieldNames, issue),
                        issue.labels(),
                        issue.parentId(),
                        issue.subIssues().nodes().stream().map(GitHubGraphQl.IssueRef::id).toList(),
                        issue.blockedBy().nodes().stream().map(GitHubGraphQl.IssueRef::id).toList(),
                        held.link(),
                        issue.updatedAt(),
                        held.archived(),
                        List.of(),
                        ItemsBoardReader.unseen(issue.blockedBy()),
                        issue.issueType(),
                        issue.closedAt(),
                        issue.subIssues().totalCount(),
                        issue.blockedBy().totalCount(),
                        ItemsBoardReader.partial(now.valuesPage(), issue),
                        ItemView.unseen(issue.labelCount(), issue.labels().size()),
                        ItemView.unseen(now.valueCount(), now.values().size())));
    }
}
