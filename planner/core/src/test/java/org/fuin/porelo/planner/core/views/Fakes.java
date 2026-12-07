package org.fuin.porelo.planner.core.views;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Role;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/** A small board and two runs over it, made by hand so the views are tested with no store. */
final class Fakes {

    static final String RUN_ME = "11111111-1111-1111-1111-111111111111";
    static final String RUN_YOU = "22222222-2222-2222-2222-222222222222";

    static final Workflow WORKFLOW =
            new Workflow(
                    List.of(
                            "Idea",
                            "Backlog",
                            "Implementing",
                            "Review",
                            "Rework",
                            "Finished",
                            "Rejected"),
                    List.of(),
                    List.of("Finished", "Rejected"),
                    List.of("Implementing", "Review", "Finished"));

    private static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH, Role.Right.REPLY));

    private static final WorkRule RULE =
            new WorkRule(
                    List.of("Backlog"),
                    "Review",
                    null,
                    null,
                    WorkRule.Per.STORY,
                    List.of("UNATTENDED"),
                    "Build {story}",
                    Map.of("codex", "gpt"),
                    AUTHOR);

    private Fakes() {}

    static Issue issue(
            final String id,
            final String state,
            final @Nullable String size,
            final @Nullable String parent,
            final @Nullable Double estimate,
            final String... blockedBy) {
        return new Issue(
                id,
                "own",
                "Issue " + id,
                state,
                size,
                List.of(blockedBy),
                parent,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                estimate,
                null,
                "High",
                List.of(),
                List.of());
    }

    static List<Issue> issues() {
        final List<Issue> issues = new ArrayList<>();
        issues.add(issue("own#1", "Backlog", "S", null, null));
        issues.add(issue("own#2", "Implementing", "M", null, 60.0));
        issues.add(issue("own#3", "Backlog", "S", "own#1", null, "own#2"));
        issues.add(issue("own#4", "Review", "S", null, null));
        issues.add(issue("own#5", "Backlog", "XS", null, 10.0, "own#4"));
        issues.add(issue("own#6", "Finished", "S", null, null));
        return issues;
    }

    /** A board of the given issues and stories over the workflow and rule of the others. */
    static Board boardOf(
            final List<Issue> issues, final List<org.fuin.porelo.planner.store.Story> stories) {
        return new Board(
                new Revision("r1"),
                WORKFLOW,
                stories,
                issues,
                new Work(Map.of("Implementing", RULE), List.of()),
                ProjectRepository.named(List.of("own", "other")),
                List.of(),
                null);
    }

    static org.fuin.porelo.planner.store.Story story(final String id, final String... issues) {
        return new org.fuin.porelo.planner.store.Story(
                id, "Story " + id, "Implementing", "High", null, List.of(issues), "", null, true);
    }

    /** Many issues in many repositories, each in the states in turn, for timing. */
    static Board manyRepositories(final int issues, final int repositories) {
        final String[] states = {"Backlog", "Implementing", "Review", "Finished"};
        final List<String> names = new ArrayList<>();
        for (int r = 0; r < repositories; r++) {
            names.add("repo" + r);
        }
        final List<Issue> list = new ArrayList<>();
        for (int i = 1; i <= issues; i++) {
            final String repository = names.get(i % repositories);
            list.add(
                    new Issue(
                            repository + "#" + i,
                            repository,
                            "Issue " + i,
                            states[i % states.length],
                            "S",
                            List.of(),
                            null,
                            null,
                            "",
                            Worker.AGENT,
                            Risk.ORDINARY,
                            null,
                            null,
                            "High",
                            List.of(),
                            List.of()));
        }
        return new Board(
                new Revision("many"),
                WORKFLOW,
                List.of(),
                list,
                new Work(Map.of("Implementing", RULE), List.of()),
                ProjectRepository.named(names),
                List.of(),
                null);
    }

    static Board board() {
        return new Board(
                new Revision("r1"),
                WORKFLOW,
                List.of(
                        new Story(
                                "own#100",
                                "A story",
                                "Implementing",
                                "High",
                                null,
                                List.of("own#1", "own#2", "own#6"),
                                "",
                                null,
                                true)),
                issues(),
                new Work(Map.of("Implementing", RULE), List.of()),
                ProjectRepository.named(List.of("own", "other")),
                List.of(),
                null);
    }

    static Run run(final String id, final String comment, final String since) {
        final WorkOrder.Task task =
                new WorkOrder.Task(
                        "own",
                        List.of("own#2"),
                        AUTHOR,
                        "codex",
                        "gpt",
                        null,
                        "UNATTENDED",
                        "prompt",
                        List.of(),
                        "basis",
                        null,
                        null,
                        List.of(),
                        Map.of(),
                        true,
                        false,
                        null);
        final Offer offer =
                new Offer(
                        id.substring(0, 8),
                        task,
                        new NextStep.Binding(
                                "own#100",
                                "own",
                                List.of("own#2"),
                                true,
                                "Implementing",
                                "UNATTENDED",
                                RULE),
                        "STARTED",
                        "task-" + id.substring(0, 4),
                        null,
                        null,
                        since,
                        null,
                        "",
                        List.of(),
                        List.of(),
                        null);
        return new Run(
                id,
                "own#100",
                "Review",
                "UNATTENDED",
                comment,
                "coordinator",
                3,
                List.of(),
                List.of(),
                since,
                List.of(offer),
                Map.of("own#2", NextStep.Progress.start(3)),
                false,
                false,
                null,
                Map.of(
                        "own#2",
                        new IssuePlace(
                                RunPlace.gate(null, "task-" + id.substring(0, 4)),
                                false,
                                "task-" + id.substring(0, 4),
                                List.of(id),
                                new IssuePlace.Review(
                                        String.valueOf(id.charAt(0)).repeat(40),
                                        ReviewOpen.Decision.OPEN,
                                        null,
                                        null,
                                        null,
                                        List.of(),
                                        0,
                                        1,
                                        0,
                                        "v1"))),
                List.of(id.substring(0, 8)),
                List.of("own#1"));
    }

    static Snapshot snapshot() {
        return new Snapshot(
                7,
                Map.of(
                        "own#100",
                        run(RUN_ME, "my words", "2026-11-01T10:00:00Z"),
                        "own#200",
                        run(RUN_YOU, "your words", "2026-11-02T10:00:00Z")),
                Map.of(),
                Map.of(),
                Map.of(),
                Map.of());
    }

    /**
     * A board of many issues and stories for timing, each story naming ten issues, one in four
     * issues blocked by the one before it, and every fifth issue sized and estimated.
     *
     * @param issues how many issues
     * @param stories how many stories
     * @return the board
     */
    static Board large(final int issues, final int stories) {
        final String[] states = {"Backlog", "Implementing", "Review", "Finished"};
        final List<Issue> list = new ArrayList<>();
        for (int i = 1; i <= issues; i++) {
            list.add(
                    issue(
                            "own#" + i,
                            states[i % states.length],
                            i % 5 == 0 ? "M" : "S",
                            null,
                            i % 5 == 0 ? 60.0 : null,
                            i % 4 == 0 ? new String[] {"own#" + (i - 1)} : new String[0]));
        }
        final List<org.fuin.porelo.planner.store.Story> list2 = new ArrayList<>();
        for (int s = 0; s < stories; s++) {
            final List<String> ids = new ArrayList<>();
            for (int k = 0; k < 10 && s * 6 + k < issues; k++) {
                ids.add("own#" + (s * 6 + k + 1));
            }
            list2.add(
                    new org.fuin.porelo.planner.store.Story(
                            "own#" + (issues + s + 1),
                            "Story " + s,
                            "Implementing",
                            "High",
                            null,
                            ids,
                            "",
                            null,
                            true));
        }
        return new Board(
                new Revision("big"),
                WORKFLOW,
                list2,
                list,
                new Work(Map.of("Implementing", RULE), List.of()),
                ProjectRepository.named(List.of("own", "other")),
                List.of(),
                null);
    }
}
