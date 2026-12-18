package org.fuin.porelo.planner.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Role;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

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

    static final Work WORK = new Work(rules(), List.of());

    private Carried() {}

    /** The rule a story of the carried workflow takes its state by. */
    static StoryState rule() {
        return StoryState.of(WORKFLOW, List.of("Rejected")).orElseThrow();
    }

    /** A board of the carried workflow with the work rules given. */
    static Board board(final Work work, final List<Story> stories, final List<Issue> issues) {
        return new Board(new Revision("r1"), WORKFLOW, stories, issues, work);
    }

    private static Map<String, WorkRule> rules() {
        final Map<String, WorkRule> rules = new LinkedHashMap<>();
        rules.put(
                "In analysis",
                stage(List.of("New", "Accepted"), "Analyzed", WorkRule.Result.ANALYSIS));
        rules.put(
                "Under estimation",
                stage(List.of("Analyzed"), "Estimated", WorkRule.Result.ESTIMATE));
        rules.put(
                "Backlog check", stage(List.of("Estimated"), "Backlog", WorkRule.Result.READINESS));
        rules.put("Implementing", rule(List.of("Backlog"), "Reading", null, null, Roles.AUTHOR));
        rules.put(
                "Reading",
                rule(
                        List.of("Implementing", "Reworking", "Review"),
                        null,
                        "Reworking",
                        null,
                        Roles.READER));
        rules.put(
                "Reworking",
                rule(List.of("Reading", "Review"), "Reading", null, null, Roles.AUTHOR));
        return rules;
    }

    private static WorkRule stage(
            final List<String> from, final String done, final WorkRule.Result result) {
        return rule(from, done, null, null, null, result, Roles.ANALYST);
    }

    private static WorkRule rule(
            final List<String> from,
            final @Nullable String then,
            final @Nullable String blocked,
            final WorkRule.@Nullable Result result,
            final Role role) {
        return rule(from, "Review", then, blocked, null, result, role);
    }

    private static WorkRule rule(
            final List<String> from,
            final String done,
            final @Nullable String then,
            final @Nullable String blocked,
            final @Nullable String repository,
            final WorkRule.@Nullable Result result,
            final Role role) {
        return new WorkRule(
                from,
                done,
                then,
                blocked,
                WorkRule.Per.REPOSITORY,
                List.of("UNATTENDED"),
                "Work on {issues} of {story}",
                Map.of("codex", "gpt"),
                Map.of(),
                result,
                role,
                repository);
    }
}
