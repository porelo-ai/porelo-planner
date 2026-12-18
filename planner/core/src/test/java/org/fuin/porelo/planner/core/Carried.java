package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;

/**
 * The workflow and the work rules the planner carries for a project that keeps no files of its own,
 * as the project file's reader hands them on.
 */
final class Carried {

    static final Workflow WORKFLOW =
            new Workflow(
                    List.of(
                            "New",
                            "Accepted",
                            "In analysis",
                            "Analyzed",
                            "Under estimation",
                            "Estimated",
                            "Backlog check",
                            "Backlog",
                            "Implementing",
                            "Reading",
                            "Reworking",
                            "Review",
                            "Finished",
                            "Rejected"),
                    List.of(
                            new Workflow.Phase("Ideas", List.of("New", "Accepted")),
                            new Workflow.Phase("Analysis", List.of("In analysis", "Analyzed")),
                            new Workflow.Phase(
                                    "Estimation", List.of("Under estimation", "Estimated")),
                            new Workflow.Phase("Backlog", List.of("Backlog check", "Backlog")),
                            new Workflow.Phase(
                                    "Build",
                                    List.of("Implementing", "Reading", "Reworking", "Review")),
                            new Workflow.Phase("Done", List.of("Finished", "Rejected"))),
                    List.of("Finished", "Rejected"),
                    List.of("Implementing", "Reading", "Reworking", "Review", "Finished"),
                    Map.of(
                            "Accepted",
                            "Accept",
                            "Backlog",
                            "Straight to Backlog",
                            "Finished",
                            "Prepare finished",
                            "Rejected",
                            "Prepare rejection"),
                    List.of(
                            "In analysis",
                            "Under estimation",
                            "Backlog check",
                            "Implementing",
                            "Reading",
                            "Reworking"),
                    "Review");

    private Carried() {}

    /** The rule a story of the carried workflow takes its state by. */
    static StoryState rule() {
        return StoryState.of(WORKFLOW, List.of("Rejected")).orElseThrow();
    }

    /** A board of the carried workflow . */
    static Board board(final List<Story> stories, final List<Issue> issues) {
        return new Board(new Revision("r1"), WORKFLOW, stories, issues);
    }
}
