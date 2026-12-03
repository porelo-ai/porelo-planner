package org.fuin.porelo.planner.app;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Role;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.WorkRule;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/** The project the planner's write-path tests and measurements run on, and the board it holds. */
final class StandInBoard {

    private StandInBoard() {}

    static final int ITEMS = 2230;
    static final int STORIES = 360;
    static final String PROJECT = "alpha";
    static final String OWN = "example-project";

    static final String CLONE = "https://example.org/store.git";
    static final List<String> CODE = List.of("example-app", "example-lib", "example-tool");

    /** The project's repositories. */
    static final List<String> REPOSITORIES = List.of(OWN, CODE.get(0), CODE.get(1), CODE.get(2));

    static final Workflow WORKFLOW =
            new Workflow(
                    List.of(
                            "Idea",
                            "Backlog",
                            "In analysis",
                            "Analyzed",
                            "Building",
                            "Reading",
                            "Reworking",
                            "Review",
                            "Finished"),
                    List.of(),
                    List.of("Finished"));

    static TrackedProject project() {
        return new TrackedProject(
                URI.create("https://github.com"),
                StandInGitHub.OWNER,
                "github",
                "7",
                org.fuin.porelo.planner.store.ProjectRepository.named(REPOSITORIES),
                WORKFLOW,
                rules(),
                "c0ffee0",
                states -> {
                    for (final String state : WORKFLOW.states()) {
                        if (states.contains(state)) {
                            return state;
                        }
                    }
                    return null;
                });
    }

    static Work rules() {
        final Map<String, WorkRule> rules = new LinkedHashMap<>();
        rules.put(
                "In analysis",
                rule(List.of("Backlog"), "Analyzed", null, null, WorkRule.Result.ANALYSIS));
        rules.put("Building", rule(List.of("Backlog"), "Review", "Reading", null, null));
        rules.put(
                "Reading",
                rule(List.of("Building", "Reworking"), "Review", null, "Reworking", null));
        rules.put("Reworking", rule(List.of("Reading"), "Review", "Reading", null, null));
        final Map<String, Role> roles = new LinkedHashMap<>();
        rules.values().forEach(rule -> roles.put(rule.role().name(), rule.role()));
        return new Work(rules, List.of(), roles);
    }

    private static WorkRule rule(
            final List<String> from,
            final String done,
            final @Nullable String then,
            final @Nullable String blocked,
            final WorkRule.@Nullable Result result) {
        return new WorkRule(
                from,
                done,
                then,
                blocked,
                WorkRule.Per.REPOSITORY,
                List.of("AGENT"),
                "Work on {story}: {issues}",
                Map.of("codex", "model"),
                Map.of(),
                result,
                Roles.forRule(blocked, result));
    }

    /** Takes a topic label from a repository, as a person does on GitHub. */
    static void dropLabel(final StandInGitHub github, final String repository) {
        github.labels(
                repository,
                org.fuin.porelo.planner.store.TopicLabels.NAMES.stream().skip(1).toList());
    }

    // ---- the board ----

    /**
     * Story 1 holds one issue, story 2 four, every other five; those beyond 300 are finished; the
     * rest stand in no story.
     */
    static void fill(final StandInGitHub github) {
        for (int at = 1; at <= STORIES; at++) {
            final StandInGitHub.Held story = github.add(OWN, "Story", "Backlog");
            github.describe(
                    story,
                    "Story " + at,
                    "**What must be true.** It gains " + at + ".\n\n## Acceptance\n\nTry it.\n",
                    null);
        }
        for (int at = 1; at <= STORIES; at++) {
            final int size = at == 1 ? 1 : at == 2 ? 4 : 5;
            for (int n = 0; n < size; n++) {
                github.under(github.held(story(at)), issue(github, CODE.get(at % CODE.size())));
            }
        }
        while (github.size() < ITEMS) {
            issue(github, OWN);
        }
        for (int at = 0; at < 4; at++) {
            github.describe(github.add("example-app", null, null), "Not listed", "A text.", null);
            github.withoutPriority(github.held(story(100 + at)));
            dropLabel(github, REPOSITORIES.get(at));
        }
    }

    private static StandInGitHub.Held issue(final StandInGitHub github, final String repository) {
        final StandInGitHub.Held held = github.add(repository, null, "Backlog");
        github.describe(held, "Issue", "**What must be true.** It works.\n", "M");
        return held;
    }

    static String story(final int at) {
        return OWN + "#" + at;
    }

    /** An issue in no story. */
    static String free(final int at) {
        return OWN + "#" + (STORIES + 1 + at);
    }
}
