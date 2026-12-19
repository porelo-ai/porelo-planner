package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.BoardTextCheck;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.jspecify.annotations.Nullable;

/** Runs the board's text check on the result file a stage hands in. */
final class ResultTextChecks {

    private ResultTextChecks() {}

    /**
     * The findings of a stage's result: each issue's plan, its lines to be checked where an
     * analysis writes them, and its findings, against the parts the board holds.
     *
     * @param board the board the result is judged against
     * @param file the result file, or null when it is missing
     * @return the findings, in the result's order
     */
    static List<BoardTextCheck.Finding> result(
            final Board board, final HandedResults.@Nullable File file) {
        final List<BoardTextCheck.Finding> findings = new ArrayList<>();
        final @Nullable List<HandedResults.@Nullable Entry> entries =
                file == null ? null : file.issues();
        if (file == null || entries == null) {
            return findings;
        }
        for (final HandedResults.@Nullable Entry entry : entries) {
            final @Nullable String id = entry == null ? null : entry.id();
            final @Nullable Issue issue = id == null ? null : board.issue(id).orElse(null);
            if (entry == null || id == null || issue == null) {
                // An entry naming no issue of the board is refused by the result's own check.
                continue;
            }
            findings.addAll(
                    BoardTextChecks.parts(
                            id,
                            issue,
                            entry.plan(),
                            "ANALYSIS".equals(file.kind()) ? entry.toBeChecked() : null,
                            entry.findings()));
        }
        return findings;
    }
}
