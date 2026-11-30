package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;
import static org.fuin.porelo.planner.core.views.Rows.reference;

import java.util.List;
import org.fuin.porelo.planner.core.OpenWork;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Warning;
import org.jspecify.annotations.Nullable;

/** One row per story of the board, in the board's order. */
final class StoryRows {

    private static final List<Column> COLUMNS =
            List.of(
                    reference("id", false, "The story's id."),
                    column("title", Type.STRING, false, "The story's title."),
                    column("state", Type.STRING, false, "The story's state."),
                    column("priority", Type.STRING, false, "The story's priority."),
                    column("size", Type.STRING, true, "The story's size."),
                    column("issues", Type.LIST, false, "The ids of the issues it names."),
                    column("issueCount", Type.INTEGER, false, "How many issues it names."),
                    column("issuesWhole", Type.BOOLEAN, false, "Whether its issues are all known."),
                    column("closedAt", Type.TIME, true, "When the story closed."),
                    column(
                            "minutesLeft",
                            Type.DECIMAL,
                            true,
                            "The minutes left over its open issues."),
                    column("labels", Type.LIST, false, "The story's labels."),
                    column("warnings", Type.LIST, false, "The kinds of the story's warnings."));

    private StoryRows() {}

    static View view(final Lookup lookup) {
        return new View("stories", "Every story of the board.", COLUMNS, () -> rows(lookup));
    }

    private static List<@Nullable Object[]> rows(final Lookup lookup) {
        final OpenWork.Counter counter = new OpenWork.Counter(lookup.board);
        final List<@Nullable Object[]> rows = Rows.list();
        for (final Story story : lookup.board.stories()) {
            final OpenWork open = counter.story(story);
            rows.add(
                    Rows.row(
                            story.id(),
                            story.title(),
                            story.state(),
                            story.priority(),
                            story.size(),
                            List.copyOf(story.issues()),
                            (long) story.issues().size(),
                            story.issuesWhole(),
                            story.closedAt(),
                            open == null ? null : open.minutes(),
                            List.copyOf(story.labels()),
                            story.warnings().stream().map(Warning::kind).toList()));
        }
        return rows;
    }
}
