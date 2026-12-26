package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;
import static org.fuin.porelo.planner.core.views.Rows.reference;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.core.work.Run;
import org.jspecify.annotations.Nullable;

/** One row per issue a visible run follows, with its reading rounds and kept place. */
final class RunIssueRows {

    private static final List<Column> COLUMNS =
            List.of(
                    column("run", Type.STRING, false, "The run's id."),
                    reference("story", false, "The run's story."),
                    reference("issue", false, "The issue."),
                    column("rounds", Type.INTEGER, false, "The reading rounds used."),
                    column("roundsMost", Type.INTEGER, false, "The reading rounds allowed."),
                    column("stopped", Type.BOOLEAN, false, "Whether the reading stopped."),
                    column("needsYou", Type.BOOLEAN, false, "Whether the issue asks the person."),
                    column("reason", Type.STRING, false, "Why it asks, or NONE."),
                    column("findings", Type.INTEGER, false, "How many findings are held."),
                    column(
                            "placeKind",
                            Type.STRING,
                            true,
                            "gate, pullRequest or ownPullRequest; null with no kept place."),
                    column(
                            "placeWaits",
                            Type.BOOLEAN,
                            false,
                            "Whether the issue's work waits at its kept place."),
                    column("decision", Type.STRING, true, "The last review's decision."),
                    column("openPoints", Type.INTEGER, true, "The last review's open points."),
                    column("reviewFindings", Type.INTEGER, true, "The last review's findings."),
                    column("reviewHeld", Type.INTEGER, true, "The last review's held items."),
                    column(
                            "again",
                            Type.BOOLEAN,
                            false,
                            "Whether the person started the place's task again."),
                    column("answer", Type.STRING, true, "The person's answer; the owner's only."),
                    column(
                            "place",
                            Type.STRING,
                            true,
                            "The kept place, without a path; the owner's only."),
                    column("task", Type.STRING, true, "The kept place's task; the owner's only."),
                    column("head", Type.STRING, true, "The last review's head; the owner's only."));

    private RunIssueRows() {}

    static View view(final RunLookup lookup) {
        return new View(
                "runIssues",
                "The issues of the runs you see.",
                COLUMNS,
                () -> rows(lookup),
                Lookup.sorted(lookup.board()));
    }

    private static List<@Nullable Object[]> rows(final RunLookup lookup) {
        final List<@Nullable Object[]> rows = Rows.list();
        for (final Run run : RunRows.seen(lookup)) {
            final boolean owned = lookup.visibility().owns(run);
            run.issues().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(
                            entry -> {
                                final NextStep.Progress progress = entry.getValue();
                                final IssuePlace kept = run.places().get(entry.getKey());
                                final IssuePlace.Review last = kept == null ? null : kept.last();
                                rows.add(
                                        Rows.row(
                                                run.id(),
                                                run.story(),
                                                entry.getKey(),
                                                (long) progress.rounds().rounds(),
                                                (long) progress.rounds().roundsMost(),
                                                progress.rounds().stopped(),
                                                progress.needsYou(),
                                                progress.reason(),
                                                (long) progress.findings().size(),
                                                kept == null ? null : kind(kept.place()),
                                                WorkRun.placeWaits(
                                                        lookup.board(), run, entry.getKey()),
                                                last == null ? null : last.decision().name(),
                                                last == null ? null : (long) last.pointsTotal(),
                                                last == null ? null : (long) last.findings(),
                                                last == null ? null : (long) last.held(),
                                                kept != null && kept.again() != null,
                                                owned ? progress.answer() : null,
                                                owned && kept != null ? place(kept) : null,
                                                owned && kept != null ? kept.task() : null,
                                                owned && last != null ? last.head() : null));
                            });
        }
        return rows;
    }

    private static String kind(final RunPlace place) {
        if (place.pullRequest() != null) {
            return "pullRequest";
        }
        return place.ownPullRequest() != null ? "ownPullRequest" : "gate";
    }

    private static String place(final IssuePlace kept) {
        final RunPlace place = kept.place();
        if (place.pullRequest() != null) {
            return place.pullRequest();
        }
        if (place.gatePush() != null) {
            final RunPlace.GatePush push = place.gatePush();
            return "gate:"
                    + (push.repository() == null ? "" : push.repository() + "/")
                    + push.name();
        }
        return "ownPullRequest:" + kept.task();
    }
}
