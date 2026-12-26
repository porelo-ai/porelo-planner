package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;
import static org.fuin.porelo.planner.core.views.Rows.reference;

import java.util.List;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.jspecify.annotations.Nullable;

/** The breaches of the stories' rules, then the issues that stand behind their story. */
final class BreachRows {

    private static final List<Column> COLUMNS =
            List.of(
                    column(
                            "rule",
                            Type.STRING,
                            false,
                            "IssueInNoStory, StoryPriorityBelowIssue, IssueFinishedOverOpenBlocker,"
                                    + " IssueClosedOverOpenSubIssue, StoryFinishedOverOpenIssue or"
                                    + " IssueBehindStory."),
                    reference("story", true, "The story; null for a breach of an issue's own."),
                    column("issues", Type.LIST, false, "The issues the breach names."),
                    column("words", Type.STRING, false, "What is wrong, in words."));

    private BreachRows() {}

    static View view(final Lookup lookup) {
        return new View(
                "breaches",
                "Where the board breaks a rule of its stories.",
                COLUMNS,
                () -> rows(lookup),
                Lookup.sorted(lookup.board));
    }

    private static List<@Nullable Object[]> rows(final Lookup lookup) {
        final List<@Nullable Object[]> rows = Rows.list();
        for (final AgentReads.Breach breach : AgentReads.breaches(lookup.board)) {
            rows.add(
                    Rows.row(
                            breach.rule().spelled(),
                            breach.story(),
                            List.copyOf(breach.issues()),
                            breach.words()));
        }
        for (final Lookup.Behind behind : lookup.behind()) {
            rows.add(
                    Rows.row(
                            "IssueBehindStory",
                            behind.story().id(),
                            List.copyOf(behind.ids()),
                            behind.warning().text()));
        }
        return rows;
    }
}
