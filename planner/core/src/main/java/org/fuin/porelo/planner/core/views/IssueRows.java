package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;

import java.util.List;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/** One row per issue of the board, in the board's order. */
final class IssueRows {

    private static final List<Column> COLUMNS =
            List.of(
                    column("id", Type.STRING, false, "The issue's id."),
                    column("repository", Type.STRING, false, "The repository the issue stands in."),
                    column("title", Type.STRING, false, "The issue's title."),
                    column("state", Type.STRING, false, "The workflow state."),
                    column(
                            "stateSince",
                            Type.TIME,
                            true,
                            "When the issue entered its state; null when its store cannot tell."),
                    column("size", Type.STRING, true, "XS, S, M, L or XL; null when not sized."),
                    column("priority", Type.STRING, true, "The issue's priority."),
                    column("parent", Type.STRING, true, "The parent issue's id."),
                    column(
                            "story",
                            Type.STRING,
                            true,
                            "The story that holds the issue, also through a parent."),
                    column("storyState", Type.STRING, true, "The state of that story."),
                    column("worker", Type.STRING, false, "AGENT or MANUAL."),
                    column("risk", Type.STRING, false, "The issue's risk."),
                    column("estimate", Type.DECIMAL, true, "The estimate in minutes."),
                    column("minutes", Type.DECIMAL, true, "The minutes taken so far."),
                    column(
                            "minutesLeft",
                            Type.DECIMAL,
                            true,
                            "The minutes left to build; null when none is known."),
                    column("openBlocker", Type.STRING, true, "The first blocker that is not done."),
                    column(
                            "behindStory",
                            Type.BOOLEAN,
                            false,
                            "Whether the issue stands before its story's state."),
                    column(
                            "atWork",
                            Type.BOOLEAN,
                            false,
                            "Whether a task of a run you see works it now."),
                    column("labels", Type.LIST, false, "The issue's labels."));

    private IssueRows() {}

    static View view(final Lookup lookup) {
        return new View(
                "issues",
                "Every issue of the board, with its story, minutes left and first open blocker.",
                COLUMNS,
                () -> rows(lookup));
    }

    private static List<@Nullable Object[]> rows(final Lookup lookup) {
        final List<@Nullable Object[]> rows = Rows.list();
        final java.util.Set<String> behind = new java.util.HashSet<>();
        lookup.behind().forEach(each -> behind.addAll(each.ids()));
        for (final Issue issue : lookup.board.issues()) {
            final Story story = lookup.storyOf(issue.id());
            rows.add(
                    Rows.row(
                            issue.id(),
                            issue.repository(),
                            issue.title(),
                            issue.state(),
                            issue.stateSince(),
                            issue.size(),
                            issue.priority(),
                            issue.parent(),
                            story == null ? null : story.id(),
                            story == null ? null : story.state(),
                            issue.worker().name(),
                            issue.risk().spelled(),
                            issue.estimate(),
                            issue.minutes(),
                            lookup.minutesLeft().get(issue.id()),
                            lookup.openBlocker(issue),
                            behind.contains(issue.id()),
                            lookup.atWork().contains(issue.id()),
                            List.copyOf(issue.labels())));
        }
        return rows;
    }
}
