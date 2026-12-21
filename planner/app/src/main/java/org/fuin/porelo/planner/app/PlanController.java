package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.fuin.porelo.planner.app.answers.Plan;
import org.fuin.porelo.planner.app.answers.PlanDraft;
import org.fuin.porelo.planner.app.answers.PlanEvents;
import org.fuin.porelo.planner.app.answers.PlanList;
import org.fuin.porelo.planner.app.answers.PlanPlacements;
import org.fuin.porelo.planner.app.answers.PlanPreview;
import org.fuin.porelo.planner.app.answers.PlanReleased;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/** Serves a project's plans, each under its id, as {@code openapi/planner.yaml} describes them. */
@RestController
public class PlanController {

    private final PlanService plans;

    /**
     * Makes the controller.
     *
     * @param plans the projects' plans
     */
    public PlanController(final PlanService plans) {
        this.plans = plans;
    }

    /**
     * Lists the project's plans.
     *
     * @param project the project's name
     * @return the plans, in the order they started
     */
    @GetMapping("/projects/{project}/plans")
    public PlanList getProjectPlans(@PathVariable("project") final String project) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        return plans.list(name);
    }

    /**
     * Drafts a new plan from the issues the person chose.
     *
     * @param project the project's name
     * @param request the request, whose body names the issues
     * @return the new draft with its open checks
     */
    @PostMapping("/projects/{project}/plans")
    public PlanDraft createDraft(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final tools.jackson.databind.JsonNode body = RequestBodies.read(request);
        if (!body.isObject() || body.size() != 1 || body.get("issues") == null) {
            throw draftRefused();
        }
        return plans.createDraft(name, scope(body.get("issues")));
    }

    /**
     * Answers a plan's draft with its open checks and its plan placed.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose {@code placements=false} leaves the placements out
     * @return the draft
     */
    @GetMapping("/projects/{project}/plans/{plan}/draft")
    public PlanDraft getDraft(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String @Nullable [] placements = request.getParameterValues("placements");
        return plans.draft(
                name, id(plan, name), placements == null || placements(placements, name));
    }

    /**
     * Sets a draft's issues the person saw.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names the issues and the revision seen
     * @return the draft with its open checks
     */
    @PutMapping("/projects/{project}/plans/{plan}/draft")
    public PlanDraft putDraft(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final tools.jackson.databind.JsonNode body = RequestBodies.read(request);
        final tools.jackson.databind.@Nullable JsonNode modes = body.get("modes");
        if (!body.isObject()
                || body.size() != (modes == null ? 2 : 3)
                || body.get("issues") == null
                || body.get("seen") == null) {
            throw draftRefused();
        }
        return plans.setDraft(
                name,
                id,
                revision(body.get("seen")),
                scope(body.get("issues")),
                modes == null ? Map.of() : modes(modes));
    }

    /**
     * Deletes a draft the person saw.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose {@code seen} names the revision seen
     * @return no content
     */
    @DeleteMapping("/projects/{project}/plans/{plan}/draft")
    public ResponseEntity<Void> deleteDraft(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final String @Nullable [] seen = request.getParameterValues("seen");
        if (seen == null || seen.length != 1 || !seen[0].matches("[1-9][0-9]{0,18}")) {
            throw WorkRefusal.invalidSettings("The call names the plan's revision seen.");
        }
        final long revision;
        try {
            revision = Long.parseLong(seen[0]);
        } catch (final NumberFormatException tooLarge) {
            throw WorkRefusal.invalidSettings("The call names the plan's revision seen.");
        }
        plans.deleteDraft(name, id, revision);
        return ResponseEntity.noContent().build();
    }

    /**
     * Releases a draft the person saw as a running plan of its own and orders its stories.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names the revision seen, the end and the tokens
     * @return the plan as it started, with what became of each order
     */
    @PostMapping("/projects/{project}/plans/{plan}/release")
    public PlanReleased releasePlan(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final tools.jackson.databind.JsonNode body = RequestBodies.read(request);
        if (!body.isObject()
                || body.size() != 3
                || body.get("seen") == null
                || !body.path("end").isString()
                || !body.path("tokens").isIntegralNumber()
                || !body.path("tokens").canConvertToLong()) {
            throw WorkRefusal.invalidSettings(
                    "A release names the revision seen, the plan's end and its tokens.");
        }
        final java.time.Instant end;
        try {
            end = java.time.OffsetDateTime.parse(body.path("end").stringValue()).toInstant();
        } catch (final java.time.format.DateTimeParseException notATime) {
            throw WorkRefusal.invalidSettings("A plan's end is a date and time.");
        }
        return plans.release(
                name,
                id,
                revision(body.get("seen")),
                new PlanDrafts.Given(end, body.path("tokens").asLong()));
    }

    /** The most issues a draft holds. */
    static final int MOST_DRAFT = 500;

    /**
     * The issues a draft's body names, each once, with its story or none; any other shape is
     * refused.
     */
    static Scope scope(final tools.jackson.databind.JsonNode issues) {
        if (!issues.isArray() || issues.size() > MOST_DRAFT) {
            throw draftRefused();
        }
        final java.util.List<Scope.Entry> entries = new java.util.ArrayList<>();
        final java.util.Set<String> named = new java.util.HashSet<>();
        for (final tools.jackson.databind.JsonNode each : issues) {
            if (!each.isObject() || each.propertyNames().stream().anyMatch(m -> !drafted(m))) {
                throw draftRefused();
            }
            final tools.jackson.databind.@Nullable JsonNode issue = each.get("issue");
            final tools.jackson.databind.@Nullable JsonNode story = each.get("story");
            if (issue == null || !issue.isString() || !(story == null || story.isString())) {
                throw draftRefused();
            }
            try {
                final String id = Ids.issue(issue.stringValue());
                final @Nullable String of = story == null ? null : Ids.story(story.stringValue());
                if (!named.add(id)) {
                    throw draftRefused();
                }
                entries.add(new Scope.Entry(id, of));
            } catch (final IllegalArgumentException invalid) {
                throw draftRefused();
            }
        }
        return new Scope(entries);
    }

    /**
     * The work modes a draft's request names, by the story's or the issue's id, in its order; their
     * fit to the work rules is judged where those are read.
     *
     * @param modes the request's member
     * @return the modes chosen
     * @throws WorkRefusal {@code InvalidSettings} for a member of any other shape, more than
     *     {@value #MOST_DRAFT} of them, or a run named twice
     */
    static Map<String, String> modes(final tools.jackson.databind.JsonNode modes) {
        if (!modes.isArray() || modes.size() > MOST_DRAFT) {
            throw modesRefused();
        }
        final Map<String, String> chosen = new java.util.LinkedHashMap<>();
        for (final tools.jackson.databind.JsonNode each : modes) {
            if (!each.isObject()
                    || each.size() != 2
                    || !(each.get("run") instanceof final tools.jackson.databind.JsonNode run)
                    || !(each.get("mode") instanceof final tools.jackson.databind.JsonNode mode)
                    || !run.isString()
                    || !mode.isString()) {
                throw modesRefused();
            }
            final String runId = run.stringValue();
            final String modeName = mode.stringValue();
            if (runId.isEmpty()
                    || runId.length() > 256
                    || modeName.isEmpty()
                    || modeName.length() > 128
                    || chosen.put(runId, modeName) != null) {
                throw modesRefused();
            }
        }
        return chosen;
    }

    private static WorkRefusal modesRefused() {
        return WorkRefusal.invalidSettings(
                "A draft's modes name at most "
                        + MOST_DRAFT
                        + " stories and issues of no story, each once, each with one mode.");
    }

    /** Whether a member is one a draft's issue names. */
    private static boolean drafted(final String member) {
        return "issue".equals(member) || "story".equals(member);
    }

    private static WorkRefusal draftRefused() {
        return WorkRefusal.invalidSettings(
                "A draft names at most "
                        + MOST_DRAFT
                        + " issues, each once by its id, with its story by its id or none.");
    }

    /**
     * Answers one plan of the project as last computed.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose {@code placements} asks for the placements
     * @return the plan
     */
    @GetMapping("/projects/{project}/plans/{plan}")
    public Plan getPlan(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        return plans.plan(
                name, id(plan, name), placements(request.getParameterValues("placements"), name));
    }

    /**
     * Ends a running plan the person saw.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names the revision seen
     * @return the plan as ended
     */
    @PostMapping("/projects/{project}/plans/{plan}/end")
    public Plan endPlan(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        return plans.end(name, id, seen(RequestBodies.read(request)));
    }

    /**
     * Answers one page of a plan's events from a revision on.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose {@code since} names the first revision wanted
     * @return the page
     */
    @GetMapping("/projects/{project}/plans/{plan}/events")
    public PlanEvents getPlanEvents(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        return plans.events(name, id, since(request.getParameterValues("since"), name));
    }

    /**
     * Sets a running plan's inputs the person saw and answers the placements they give.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names the inputs and the revision seen
     * @return the placements at the plan's revision after them
     */
    @PatchMapping("/projects/{project}/plans/{plan}/inputs")
    public PlanPlacements setPlanInputs(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final tools.jackson.databind.JsonNode body = RequestBodies.read(request);
        return plans.setInputs(name, id, revision(body.get("seen")), inputs(body));
    }

    /**
     * Answers a running plan as given inputs and a further story would place it; nothing is saved.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names the inputs, a further story and the revision
     *     seen, and whose {@code placements} asks for every placement
     * @return the preview
     */
    @PostMapping("/projects/{project}/plans/{plan}/preview")
    public PlanPreview previewPlan(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final boolean placements = placements(request.getParameterValues("placements"), name);
        final tools.jackson.databind.JsonNode body = RequestBodies.read(request);
        if (!body.isObject()
                || body.propertyNames().stream().anyMatch(m -> !PREVIEW_MEMBERS.contains(m))) {
            throw previewRefused();
        }
        final tools.jackson.databind.@Nullable JsonNode inputs = body.get("inputs");
        if (inputs == null || !inputs.isObject() || inputs.has("seen")) {
            throw previewRefused();
        }
        final tools.jackson.databind.@Nullable JsonNode story = body.get("story");
        final @Nullable String further;
        if (story == null) {
            further = null;
        } else if (story.isString()) {
            try {
                further = org.fuin.porelo.planner.store.Ids.story(story.stringValue());
            } catch (final IllegalArgumentException invalid) {
                throw Refusal.invalidName("The story id is invalid.", Map.of("project", name));
            }
        } else {
            throw previewRefused();
        }
        return plans.preview(
                name, id, revision(body.get("seen")), inputs(inputs), further, placements);
    }

    private static final java.util.Set<String> PREVIEW_MEMBERS =
            java.util.Set.of("inputs", "story", "seen");

    private static WorkRefusal previewRefused() {
        return WorkRefusal.invalidSettings(
                "A preview names the inputs in their shape, a further story by its id, and the"
                        + " revision seen.");
    }

    /**
     * Gives a running plan the name the person chose and answers the plan.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names the new name and the revision seen
     * @return the plan at its revision after the rename
     */
    @PutMapping("/projects/{project}/plans/{plan}/name")
    public Plan renamePlan(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final tools.jackson.databind.JsonNode body = RequestBodies.read(request);
        if (!body.isObject()
                || body.propertyNames().stream()
                        .anyMatch(m -> !"name".equals(m) && !"seen".equals(m))
                || body.get("name") == null
                || !body.get("name").isString()) {
            throw WorkRefusal.invalidSettings("A plan's rename names name and seen alone.");
        }
        return plans.rename(name, id, revision(body.get("seen")), body.get("name").asString());
    }

    /** A plan's id as the path names it; one of no form is refused. */
    static String id(final String plan, final String project) {
        if (!org.fuin.porelo.planner.core.work.PlanIds.valid(plan)) {
            throw Refusal.invalidName("The plan id is invalid.", Map.of("project", project));
        }
        return plan;
    }

    /** The inputs a body names; a member it does not know or of the wrong shape is refused. */
    static InputsChange inputs(final tools.jackson.databind.JsonNode body) {
        if (!body.isObject()) {
            throw inputsRefused();
        }
        for (final String member : body.propertyNames()) {
            if (!INPUT_MEMBERS.contains(member)) {
                throw inputsRefused();
            }
        }
        final tools.jackson.databind.JsonNode usage = body.get("usage");
        if (usage != null
                && (!usage.isObject()
                        || !usage.has("tokens")
                        || usage.propertyNames().stream()
                                .anyMatch(m -> !"tokens".equals(m) && !"perModel".equals(m)))) {
            throw inputsRefused();
        }
        try {
            return new InputsChange(
                    issues(body.get("issueOrder")),
                    counts(body.get("subAgents"), n -> count(n, 0)),
                    count(body.get("wip"), 1),
                    instant(body.get("end")),
                    usage == null ? null : number(usage.get("tokens"), 1),
                    usage == null ? null : counts(usage.get("perModel"), n -> number(n, 1)),
                    bounds(body.get("storyBounds")));
        } catch (final IllegalArgumentException
                | ArithmeticException
                | java.time.DateTimeException refused) {
            throw inputsRefused();
        }
    }

    private static final java.util.Set<String> INPUT_MEMBERS =
            java.util.Set.of(
                    "issueOrder", "subAgents", "wip", "end", "usage", "storyBounds", "seen");

    private static WorkRefusal inputsRefused() {
        return WorkRefusal.invalidSettings(
                "The plan's inputs name issueOrder, subAgents, wip, end, usage, storyBounds and"
                        + " the revision seen, each in its shape.");
    }

    private static java.util.@Nullable List<String> issues(
            final tools.jackson.databind.@Nullable JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("not a list");
        }
        final java.util.List<String> issues = new java.util.ArrayList<>();
        for (final tools.jackson.databind.JsonNode issue : node) {
            if (!issue.isString()) {
                throw new IllegalArgumentException("not an issue");
            }
            issues.add(issue.stringValue());
        }
        return issues;
    }

    /** A whole number of at least {@code least}, as a long. */
    private static @Nullable Long number(
            final tools.jackson.databind.@Nullable JsonNode node, final long least) {
        if (node == null) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() < least) {
            throw new IllegalArgumentException("not a count");
        }
        return node.asLong();
    }

    /** A whole number of at least {@code least} that fits an int. */
    private static @Nullable Integer count(
            final tools.jackson.databind.@Nullable JsonNode node, final long least) {
        final @Nullable Long number = number(node, least);
        if (number == null) {
            return null;
        }
        return Math.toIntExact(number);
    }

    private static <T> java.util.@Nullable Map<String, T> counts(
            final tools.jackson.databind.@Nullable JsonNode node,
            final java.util.function.Function<tools.jackson.databind.JsonNode, @Nullable T> as) {
        if (node == null) {
            return null;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("not a map");
        }
        final java.util.Map<String, T> counts = new java.util.LinkedHashMap<>();
        for (final String name : node.propertyNames()) {
            counts.put(name, java.util.Objects.requireNonNull(as.apply(node.required(name))));
        }
        return counts;
    }

    private static java.time.@Nullable Instant instant(
            final tools.jackson.databind.@Nullable JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isString()) {
            throw new IllegalArgumentException("not a time");
        }
        return java.time.OffsetDateTime.parse(node.stringValue()).toInstant();
    }

    private static java.util.@Nullable Map<String, Bounds.StoryBound> bounds(
            final tools.jackson.databind.@Nullable JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("not a map");
        }
        final java.util.Map<String, Bounds.StoryBound> bounds = new java.util.LinkedHashMap<>();
        for (final String story : node.propertyNames()) {
            final tools.jackson.databind.JsonNode bound = node.get(story);
            if (bound == null
                    || !bound.isObject()
                    || bound.size() != 2
                    || !bound.has("issues")
                    || !bound.has("minutes")) {
                throw new IllegalArgumentException("not a bound");
            }
            bounds.put(
                    story,
                    new Bounds.StoryBound(
                            java.util.Objects.requireNonNull(count(bound.get("issues"), 0)),
                            java.util.Objects.requireNonNull(count(bound.get("minutes"), 0))));
        }
        return bounds;
    }

    /** Whether the placements are asked for: absent or false, or true, given once. */
    static boolean placements(final String @Nullable [] given, final String project) {
        if (given == null) {
            return false;
        }
        if (given.length == 1 && ("true".equals(given[0]) || "false".equals(given[0]))) {
            return "true".equals(given[0]);
        }
        throw Refusal.invalidName(
                "The placements query parameter is true or false.", Map.of("project", project));
    }

    /** The revision {@code since} names, given once as a decimal from 1 on. */
    static long since(final String @Nullable [] given, final String project) {
        if (given != null && given.length == 1 && given[0].matches("[1-9][0-9]{0,18}")) {
            try {
                return Long.parseLong(given[0]);
            } catch (final NumberFormatException tooLarge) {
                // Refused below as any other value that names no revision.
            }
        }
        throw Refusal.invalidName(
                "The since query parameter is one revision from 1 on.", Map.of("project", project));
    }

    /** The revision a body's {@code seen} names; nothing else is taken. */
    static long seen(final tools.jackson.databind.JsonNode body) {
        if (body.size() != 1) {
            throw WorkRefusal.invalidSettings("The plan's end names the revision seen alone.");
        }
        return revision(body.get("seen"));
    }

    /** The revision a {@code seen} object names. */
    private static long revision(final tools.jackson.databind.@Nullable JsonNode seen) {
        if (seen == null
                || !seen.isObject()
                || seen.size() != 1
                || !seen.path("revision").isIntegralNumber()
                || !seen.path("revision").canConvertToLong()
                || seen.path("revision").asLong() < 1) {
            throw WorkRefusal.invalidSettings("The call names the plan's revision seen.");
        }
        return seen.path("revision").asLong();
    }
}
