package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.local.LocalDirectoryStores;
import org.fuin.porelo.planner.store.local.LocalItemFiles;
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
                            List.of("Finished"))
                    .marked(List.of("In analysis", "Building", "Reading", "Reworking"), "Review");

    /** The same states, building right after the backlog and measured, so its backlog is known. */
    static final Workflow PLANNABLE =
            new Workflow(
                            List.of(
                                    "Idea",
                                    "In analysis",
                                    "Analyzed",
                                    "Backlog",
                                    "Building",
                                    "Reading",
                                    "Reworking",
                                    "Review",
                                    "Finished"),
                            List.of(),
                            List.of("Finished"),
                            List.of("Building"))
                    .marked(List.of("Building", "Reading", "Reworking"), "Review");

    /** The same states, In analysis marked as the pre-analysis of a story without issues. */
    static final Workflow PRE_ANALYZED =
            new Workflow(WORKFLOW.states(), List.of(), WORKFLOW.closed(), List.of("Building"))
                    .marked(WORKFLOW.working(), WORKFLOW.review())
                    .withPreAnalysis("In analysis");

    static TrackedProject project() {
        return project(WORKFLOW);
    }

    static TrackedProject project(final Workflow workflow) {
        return new TrackedProject(
                URI.create(StandInTracker.FORGE),
                StandInTracker.OWNER,
                "adapter",
                org.fuin.porelo.planner.store.ProjectRepository.named(REPOSITORIES),
                workflow,
                "c0ffee0",
                states -> {
                    for (final String state : WORKFLOW.states()) {
                        if (states.contains(state)) {
                            return state;
                        }
                    }
                    return null;
                },
                "github",
                StandInTracker.BOARD);
    }

    /** The same project, its items kept in a local directory. */
    static TrackedProject local() {
        return local(WORKFLOW);
    }

    static TrackedProject local(final Workflow workflow) {
        final TrackedProject tracked = project(workflow);
        return new TrackedProject(
                null,
                "",
                LocalDirectoryStores.KIND,
                tracked.repositories(),
                workflow,
                "c0ffee0",
                tracked.storyStates());
    }

    /**
     * Lays the board the stand-in holds down as a local directory's files, the issues it does not
     * list left out.
     */
    static void lay(final StandInTracker tracker, final Path items) throws IOException {
        final Map<String, String> parents = new HashMap<>();
        for (int at = 1; at <= STORIES; at++) {
            final String story = story(at);
            tracker.childrenOf(story).forEach(id -> parents.put(id, story));
        }
        for (final String id : tracker.listed()) {
            final StandInTracker.Held held = tracker.held(id);
            final boolean story = id.startsWith(OWN + "#") && held.number() <= STORIES;
            final Map<String, String> choices = new LinkedHashMap<>();
            if (!story) {
                choices.put(FieldNames.STATUS, "Backlog");
            }
            for (final String field :
                    List.of(FieldNames.PRIORITY, FieldNames.SIZE, FieldNames.WORKER)) {
                final String value = held.field(field);
                if (value != null) {
                    choices.put(field, value);
                }
            }
            LocalItemFiles.write(
                    items,
                    id,
                    story,
                    held.title(),
                    held.body(),
                    parents.get(id),
                    story ? tracker.childrenOf(id) : List.of(),
                    choices);
        }
    }

    static Work rules() {
        final Map<String, WorkRule> rules = new LinkedHashMap<>();
        rules.put(
                "In analysis",
                rule(List.of("Backlog"), "Analyzed", null, null, WorkRule.Result.READINESS));
        rules.put("Building", rule(List.of("Backlog"), "Review", "Reading", null, null));
        rules.put(
                "Reading",
                rule(List.of("Building", "Reworking"), "Review", null, "Reworking", null));
        rules.put("Reworking", rule(List.of("Reading", "Review"), "Review", "Reading", null, null));
        final Map<String, Role> roles = new LinkedHashMap<>();
        rules.values().forEach(rule -> roles.put(rule.role().name(), rule.role()));
        return new Work(rules, List.of(), roles);
    }

    /** The rules given, each letting its tasks run with nobody first, as a plan starts them. */
    static Work unattended(final Work given) {
        final Map<String, WorkRule> rules = new LinkedHashMap<>();
        given.rules()
                .forEach(
                        (state, rule) ->
                                rules.put(
                                        state,
                                        new WorkRule(
                                                rule.from(),
                                                rule.done(),
                                                rule.then(),
                                                rule.blocked(),
                                                rule.per(),
                                                List.of("UNATTENDED", "AGENT"),
                                                rule.order(),
                                                rule.models(),
                                                rule.risks(),
                                                rule.result(),
                                                rule.role())));
        return new Work(rules, given.faults(), given.roles());
    }

    /** The same rules, the analysis state's rule asking for the story's analysis. */
    static Work analyzing() {
        final Work plain = rules();
        final Map<String, WorkRule> rules = new LinkedHashMap<>(plain.rules());
        rules.put(
                "In analysis",
                rule(List.of("Backlog"), "Analyzed", null, null, WorkRule.Result.ANALYSIS));
        final Map<String, Role> roles = new LinkedHashMap<>(plain.roles());
        rules.values().forEach(rule -> roles.put(rule.role().name(), rule.role()));
        return new Work(rules, List.of(), roles);
    }

    static WorkRule rule(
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

    // ---- the board ----

    /**
     * Story 1 holds one issue, story 2 four, every other five; those beyond 300 are finished; the
     * rest stand in no story; four stories have no priority, and each repository lacks one topic
     * label.
     */
    static void fill(final StandInTracker tracker) {
        for (int at = 0; at < 4; at++) {
            tracker.withoutPriority(story(100 + at));
        }
        for (int at = 1; at <= STORIES; at++) {
            final StandInTracker.Held story =
                    tracker.add(
                            OWN,
                            org.fuin.porelo.planner.store.issues.IssueMapping.STORY_TYPE,
                            "Backlog");
            tracker.describe(
                    story,
                    "Story " + at,
                    "**What must be true.** It gains " + at + ".\n\n## Acceptance\n\nTry it.\n",
                    null);
        }
        for (int at = 1; at <= STORIES; at++) {
            final int size = at == 1 ? 1 : at == 2 ? 4 : 5;
            for (int n = 0; n < size; n++) {
                tracker.under(tracker.held(story(at)), issue(tracker, CODE.get(at % CODE.size())));
            }
        }
        while (tracker.size() < ITEMS) {
            issue(tracker, OWN);
        }
        for (int at = 0; at < 4; at++) {
            tracker.describe(tracker.add("example-app", null, null), "Not listed", "A text.", null);
            tracker.labelsBut(REPOSITORIES.get(at), 1);
        }
    }

    private static StandInTracker.Held issue(
            final StandInTracker tracker, final String repository) {
        final StandInTracker.Held held = tracker.add(repository, null, "Backlog");
        tracker.describe(held, "Issue", "**What must be true.** It works.\n", "M");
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
