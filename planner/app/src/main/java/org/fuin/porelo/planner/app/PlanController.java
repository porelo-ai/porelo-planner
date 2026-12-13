package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.fuin.porelo.planner.app.answers.Plan;
import org.fuin.porelo.planner.app.answers.PlanEvents;
import org.fuin.porelo.planner.app.answers.PlanPlacements;
import org.fuin.porelo.planner.app.answers.PlanPreview;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/** Serves a project's plan as {@code openapi/planner.yaml} describes it. */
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
     * Answers the project's plan as last computed.
     *
     * @param project the project's name
     * @param request the request, whose {@code placements} asks for the placements
     * @return the plan
     */
    @GetMapping("/projects/{project}/plan")
    public Plan getPlan(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        return plans.plan(name, placements(request.getParameterValues("placements"), name));
    }

    /**
     * Ends the running plan the person saw.
     *
     * @param project the project's name
     * @param request the request, whose body names the revision seen
     * @return the plan as ended
     */
    @PostMapping("/projects/{project}/plan/end")
    public Plan endPlan(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        return plans.end(name, seen(WorkRequests.read(request)));
    }

    /**
     * Answers one page of the plan's events from a revision on.
     *
     * @param project the project's name
     * @param request the request, whose {@code since} names the first revision wanted
     * @return the page
     */
    @GetMapping("/projects/{project}/plan/events")
    public PlanEvents getPlanEvents(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        return plans.events(name, since(request.getParameterValues("since"), name));
    }

    /**
     * Sets the running plan's inputs the person saw and answers the placements they give.
     *
     * @param project the project's name
     * @param request the request, whose body names the inputs and the revision seen
     * @return the placements at the plan's revision after them
     */
    @PatchMapping("/projects/{project}/plan/inputs")
    public PlanPlacements setPlanInputs(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final tools.jackson.databind.JsonNode body = WorkRequests.read(request);
        return plans.setInputs(name, revision(body.get("seen")), inputs(body));
    }

    /**
     * Answers the running plan as given inputs and a further story would place it; nothing is
     * saved.
     *
     * @param project the project's name
     * @param request the request, whose body names the inputs, a further story and the revision
     *     seen, and whose {@code placements} asks for every placement
     * @return the preview
     */
    @PostMapping("/projects/{project}/plan/preview")
    public PlanPreview previewPlan(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final boolean placements = placements(request.getParameterValues("placements"), name);
        final tools.jackson.databind.JsonNode body = WorkRequests.read(request);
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
        return plans.preview(name, revision(body.get("seen")), inputs(inputs), further, placements);
    }

    private static final java.util.Set<String> PREVIEW_MEMBERS =
            java.util.Set.of("inputs", "story", "seen");

    private static WorkRefusal previewRefused() {
        return WorkRefusal.invalidSettings(
                "A preview names the inputs in their shape, a further story by its id, and the"
                        + " revision seen.");
    }

    /**
     * Gives the running plan the name the person chose and answers the plan.
     *
     * @param project the project's name
     * @param request the request, whose body names the new name and the revision seen
     * @return the plan at its revision after the rename
     */
    @PutMapping("/projects/{project}/plan/name")
    public Plan renamePlan(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final tools.jackson.databind.JsonNode body = WorkRequests.read(request);
        if (!body.isObject()
                || body.propertyNames().stream()
                        .anyMatch(m -> !"name".equals(m) && !"seen".equals(m))
                || body.get("name") == null
                || !body.get("name").isString()) {
            throw WorkRefusal.invalidSettings("A plan's rename names name and seen alone.");
        }
        return plans.rename(name, revision(body.get("seen")), body.get("name").asString());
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
                    stories(body.get("storyOrder")),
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
                    "storyOrder", "subAgents", "wip", "end", "usage", "storyBounds", "seen");

    private static WorkRefusal inputsRefused() {
        return WorkRefusal.invalidSettings(
                "The plan's inputs name storyOrder, subAgents, wip, end, usage, storyBounds and"
                        + " the revision seen, each in its shape.");
    }

    private static java.util.@Nullable List<String> stories(
            final tools.jackson.databind.@Nullable JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("not a list");
        }
        final java.util.List<String> stories = new java.util.ArrayList<>();
        for (final tools.jackson.databind.JsonNode story : node) {
            if (!story.isString()) {
                throw new IllegalArgumentException("not a story");
            }
            stories.add(story.stringValue());
        }
        return stories;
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
