package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.planner.Plan;
import org.fuin.porelo.contracts.planner.PlanCandidates;
import org.fuin.porelo.contracts.planner.PlanDeputyRequest;
import org.fuin.porelo.contracts.planner.PlanDraft;
import org.fuin.porelo.contracts.planner.PlanDraftCreateRequest;
import org.fuin.porelo.contracts.planner.PlanDraftIssue;
import org.fuin.porelo.contracts.planner.PlanDraftModeChoice;
import org.fuin.porelo.contracts.planner.PlanDraftRequest;
import org.fuin.porelo.contracts.planner.PlanEndRequest;
import org.fuin.porelo.contracts.planner.PlanEvents;
import org.fuin.porelo.contracts.planner.PlanInputs;
import org.fuin.porelo.contracts.planner.PlanInputsRequest;
import org.fuin.porelo.contracts.planner.PlanList;
import org.fuin.porelo.contracts.planner.PlanPlacements;
import org.fuin.porelo.contracts.planner.PlanPreview;
import org.fuin.porelo.contracts.planner.PlanPreviewRequest;
import org.fuin.porelo.contracts.planner.PlanReadMark;
import org.fuin.porelo.contracts.planner.PlanReadRequest;
import org.fuin.porelo.contracts.planner.PlanReleaseRequest;
import org.fuin.porelo.contracts.planner.PlanReleased;
import org.fuin.porelo.contracts.planner.PlanRenameRequest;
import org.fuin.porelo.contracts.planner.PlanReport;
import org.fuin.porelo.contracts.planner.PlanSeen;
import org.fuin.porelo.contracts.planner.PlanStoryBound;
import org.fuin.porelo.contracts.planner.PlanTokens;
import org.fuin.porelo.contracts.planner.PlanVariant;
import org.fuin.porelo.contracts.planner.PlanVariantRequest;
import org.fuin.porelo.contracts.planner.PlanVariantTakeRequest;
import org.fuin.porelo.contracts.planner.PlanVariants;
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

/** Serves a project's plans, each under its id, as the contract describes them. */
@RestController
public class PlanController {

    /** The most characters of a search's text. */
    private static final int LONGEST_TEXT = 1000;

    /** What {@link String#isBlank} takes for a blank, so a text not blank has a part. */
    private static final Pattern BLANKS = Pattern.compile("\\p{javaWhitespace}+");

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
     * Answers which issues of the board a draft can release, and why not the others.
     *
     * @param project the project's name
     * @param request the request, whose {@code text} names what to look for
     * @return the issues
     */
    @GetMapping("/projects/{project}/plan-candidates")
    public PlanCandidates planCandidates(
            @PathVariable("project") final String project, final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        return plans.candidates(name, parts(request.getParameterValues("text"), name));
    }

    /** The parts of a search's text, split at blanks; none where no text is sent. */
    private static List<String> parts(final String @Nullable [] text, final String project) {
        if (text == null) {
            return List.of();
        }
        if (text.length != 1
                || text[0].isBlank()
                || text[0].codePointCount(0, text[0].length()) > LONGEST_TEXT) {
            throw Refusal.invalidName(
                    "The text query parameter takes 1 to "
                            + LONGEST_TEXT
                            + " characters, not blanks alone.",
                    Map.of("project", project));
        }
        return BLANKS.splitAsStream(text[0]).filter(part -> !part.isEmpty()).toList();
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
        final SentBody.Draft<PlanDraftCreateRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(PlanDraftCreateRequest::readDraft);
        if (!body.whole()) {
            throw draftRefused();
        }
        return plans.createDraft(name, scope(body, body.read().issues()));
    }

    /**
     * Answers a plan's draft with its open checks and its plan placed; the person's read makes the
     * draft's missing analysis, a task's makes none.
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
                name,
                id(plan, name),
                placements == null || placements(placements, name),
                !Caller.of(request).task());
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
        final SentBody.Draft<PlanDraftRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(PlanDraftRequest::readDraft);
        if (body.missing("issues") || body.missing("seen") || body.unknown("")) {
            throw draftRefused();
        }
        final PlanDraftRequest.Draft read = body.read();
        return plans.setDraft(
                name,
                id,
                revision(body, read.seen()),
                scope(body, read.issues()),
                body.holds("modes") ? modes(body, read.modes()) : Map.of());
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
        final SentBody.Draft<PlanReleaseRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(PlanReleaseRequest::readDraft);
        final String asked = body.read().end();
        final Long tokens = body.read().tokens();
        final Boolean deputy = body.read().deputy();
        if (body.missing("seen")
                || body.unknown("")
                || asked == null
                || tokens == null
                || deputy == null) {
            throw WorkRefusal.invalidSettings(
                    "A release names the revision seen, the plan's end, its tokens and whether its"
                            + " deputy is switched on.");
        }
        final java.time.Instant end;
        try {
            end = java.time.OffsetDateTime.parse(asked).toInstant();
        } catch (final java.time.format.DateTimeParseException notATime) {
            throw WorkRefusal.invalidSettings("A plan's end is a date and time.");
        }
        final PlanDrafts.Given given = new PlanDrafts.Given(end, tokens, deputy);
        // Before the plan is looked up, so a wrong end is never told as a missing plan.
        final @Nullable String problem = given.endProblem(java.time.Instant.now());
        if (problem != null) {
            throw WorkRefusal.invalidSettings(problem);
        }
        return plans.release(name, id, revision(body, body.read().seen()), given);
    }

    /** The most issues a draft holds. */
    static final int MOST_DRAFT = 500;

    /**
     * The issues a draft's body names, each once, with its story or none; any other shape is
     * refused.
     */
    private static Scope scope(
            final SentBody.Draft<?> body,
            final @Nullable List<PlanDraftIssue.@Nullable Draft> issues) {
        if (issues == null || issues.size() > MOST_DRAFT) {
            throw draftRefused();
        }
        final List<Scope.Entry> entries = new ArrayList<>();
        final Set<String> named = new HashSet<>();
        for (final PlanDraftIssue.@Nullable Draft each : issues) {
            final String at = "issues[" + entries.size() + "]";
            if (each == null || body.unknown(at)) {
                throw draftRefused();
            }
            final String issue = each.issue();
            final String story = each.story();
            if (issue == null || story == null && body.holds(at + ".story")) {
                throw draftRefused();
            }
            try {
                final String id = Ids.issue(issue);
                final @Nullable String of = story == null ? null : Ids.story(story);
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
     * @param body the request's body
     * @param modes the member as read
     * @return the modes chosen
     * @throws WorkRefusal {@code InvalidSettings} for a member of any other shape, more than
     *     {@value #MOST_DRAFT} of them, or a run named twice
     */
    private static Map<String, String> modes(
            final SentBody.Draft<?> body,
            final @Nullable List<PlanDraftModeChoice.@Nullable Draft> modes) {
        if (modes == null || modes.size() > MOST_DRAFT) {
            throw modesRefused();
        }
        final Map<String, String> chosen = new LinkedHashMap<>();
        for (final PlanDraftModeChoice.@Nullable Draft each : modes) {
            if (each == null || body.unknown("modes[" + chosen.size() + "]")) {
                throw modesRefused();
            }
            final String run = each.run();
            final String mode = each.mode();
            if (run == null
                    || run.isEmpty()
                    || run.length() > 256
                    || mode == null
                    || mode.isEmpty()
                    || mode.length() > 128
                    || chosen.put(run, mode) != null) {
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
        final SentBody.Draft<PlanEndRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(PlanEndRequest::readDraft);
        if (body.missing("seen") || body.unknown("")) {
            throw WorkRefusal.invalidSettings("The plan's end names the revision seen alone.");
        }
        return plans.end(name, id, revision(body, body.read().seen()));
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
     * What happened under one plan, page by page from a revision on; reading marks nothing as read.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose {@code since} names the first revision wanted; without it
     *     the person's report starts after what they marked as read, a task's at the plan's start
     * @return the page
     */
    @GetMapping("/projects/{project}/plans/{plan}/report")
    public PlanReport getPlanReport(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final String @Nullable [] since = request.getParameterValues("since");
        return plans.report(
                name, id, since == null ? null : since(since, name), !Caller.of(request).task());
    }

    /**
     * Marks one plan's report as read up to a revision.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names the last revision read
     * @return the mark as it then stands
     */
    @PutMapping("/projects/{project}/plans/{plan}/report/read")
    public PlanReadMark markPlanRead(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final PlanReadRequest body =
                SentBody.of(request, SentBody.MOST)
                        .whole(
                                PlanReadRequest::read,
                                () ->
                                        WorkRefusal.invalidSettings(
                                                "A mark as read names revision alone."));
        return plans.markRead(name, id, body.revision());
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
        final SentBody.Draft<PlanInputsRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(PlanInputsRequest::readDraft);
        final PlanInputsRequest.Draft read = body.read();
        return plans.setInputs(
                name,
                id,
                revision(body, read.seen()),
                inputs(
                        body,
                        new PlanInputs.Draft(
                                read.issueOrder(),
                                read.subAgents(),
                                read.wip(),
                                read.end(),
                                read.usage(),
                                read.storyBounds())));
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
        final SentBody.Draft<PlanPreviewRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(PlanPreviewRequest::readDraft);
        final PlanInputs.Draft inputs = body.read().inputs();
        if (body.unknown("") || inputs == null || body.holds("inputs.seen")) {
            throw previewRefused();
        }
        final String story = body.read().story();
        if (story == null && body.holds("story")) {
            throw previewRefused();
        }
        final @Nullable String further;
        try {
            further = story == null ? null : Ids.story(story);
        } catch (final IllegalArgumentException invalid) {
            throw Refusal.invalidName("The story id is invalid.", Map.of("project", name));
        }
        return plans.preview(
                name,
                id,
                revision(body, body.read().seen()),
                inputs(body, inputs),
                further,
                placements);
    }

    /**
     * Answers one page of the variants the person kept of a plan.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose {@code after} names the variant the page starts after
     * @return the page
     */
    @GetMapping("/projects/{project}/plans/{plan}/variants")
    public PlanVariants getVariants(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final String @Nullable [] after = request.getParameterValues("after");
        return plans.variants(name, id, after == null ? null : variant(after, "after", name));
    }

    /**
     * Keeps inputs of a running plan as a variant under a name.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names the variant, its inputs and the revision seen
     * @return the variant as kept
     */
    @PutMapping("/projects/{project}/plans/{plan}/variants")
    public PlanVariant putVariant(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final PlanVariantRequest body =
                SentBody.of(request, SentBody.MOST)
                        .whole(PlanVariantRequest::read, PlanController::variantRefused);
        final @Nullable PlanInputs inputs = body.inputs();
        return plans.keepVariant(
                name,
                id,
                seen(body.seen()),
                body.name(),
                inputs(
                        inputs == null
                                ? PlanInputs.Draft.EMPTY
                                : PlanInputs.readDraft(inputs.toDocument()).draft()));
    }

    /**
     * Removes a variant of a running plan.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose {@code name} names the variant
     * @return no content
     */
    @DeleteMapping("/projects/{project}/plans/{plan}/variants")
    public ResponseEntity<Void> removeVariant(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        plans.removeVariant(name, id, variant(request.getParameterValues("name"), "name", name));
        return ResponseEntity.noContent().build();
    }

    /**
     * Makes a variant's inputs the running plan's and answers the placements they give.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names the variant and the revision seen
     * @return the placements at the plan's revision after them
     */
    @PostMapping("/projects/{project}/plans/{plan}/variants/take")
    public PlanPlacements takeVariant(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final PlanVariantTakeRequest body =
                SentBody.of(request, SentBody.MOST)
                        .whole(PlanVariantTakeRequest::read, PlanController::variantRefused);
        return plans.takeVariant(name, id, seen(body.seen()), body.name());
    }

    private static WorkRefusal variantRefused() {
        return WorkRefusal.invalidSettings(
                "A variant names name, seen and, to keep it, inputs, each in its shape.");
    }

    /** The revision the person saw. */
    private static long seen(final PlanSeen seen) {
        if (seen.revision() < 1) {
            throw WorkRefusal.invalidSettings("The call names the plan's revision seen.");
        }
        return seen.revision();
    }

    /** The variant's name a query parameter gives, once. */
    private static String variant(
            final String @Nullable [] given, final String parameter, final String project) {
        final @Nullable String kept =
                given == null || given.length != 1
                        ? null
                        : org.fuin.porelo.planner.core.plan.PlanFold.checkedName(given[0]);
        if (kept == null) {
            throw Refusal.invalidName(
                    "The " + parameter + " query parameter is one variant's name.",
                    Map.of("project", project));
        }
        return kept;
    }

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
        final SentBody.Draft<PlanRenameRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(PlanRenameRequest::readDraft);
        final String renamed = body.read().name();
        if (body.unknown("") || renamed == null) {
            throw WorkRefusal.invalidSettings("A plan's rename names name and seen alone.");
        }
        return plans.rename(name, id, revision(body, body.read().seen()), renamed);
    }

    /**
     * Switches a running plan's deputy on or off and answers the plan. The person's alone: the
     * access filter lets no task call it.
     *
     * @param project the project's name
     * @param plan the plan's id
     * @param request the request, whose body names whether it is to be on
     * @return the plan after the switch
     */
    @PutMapping("/projects/{project}/plans/{plan}/deputy")
    public Plan switchDeputy(
            @PathVariable("project") final String project,
            @PathVariable("plan") final String plan,
            final HttpServletRequest request) {
        final String name = BoardController.name(project);
        plans.requireInstallation(name);
        final String id = id(plan, name);
        final SentBody.Draft<PlanDeputyRequest.Draft> body =
                SentBody.of(request, SentBody.MOST).as(PlanDeputyRequest::readDraft);
        final Boolean on = body.read().on();
        if (body.unknown("") || on == null) {
            throw WorkRefusal.invalidSettings("A switch of a plan's deputy names on alone.");
        }
        return plans.switchDeputy(name, id, on);
    }

    /** A plan's id as the path names it; one of no form is refused. */
    static String id(final String plan, final String project) {
        if (!org.fuin.porelo.planner.core.work.PlanIds.valid(plan)) {
            throw Refusal.invalidName("The plan id is invalid.", Map.of("project", project));
        }
        return plan;
    }

    /**
     * The inputs a body names; a member it does not know or of the wrong shape is refused, once the
     * body's other members are known to be sound.
     */
    private static InputsChange inputs(
            final SentBody.Draft<?> body, final PlanInputs.Draft inputs) {
        if (!body.whole()) {
            throw inputsRefused();
        }
        return inputs(inputs);
    }

    /** The inputs a sound body names; a count or a time outside its range is refused. */
    private static InputsChange inputs(final PlanInputs.Draft inputs) {
        final PlanTokens.Draft usage = inputs.usage();
        final String end = inputs.end();
        try {
            return new InputsChange(
                    issues(inputs.issueOrder()),
                    counts(inputs.subAgents(), count -> count(count, 0)),
                    count(inputs.wip(), 1),
                    end == null ? null : java.time.OffsetDateTime.parse(end).toInstant(),
                    usage == null ? null : number(usage.tokens(), 1),
                    usage == null ? null : counts(usage.perModel(), count -> number(count, 1)),
                    bounds(inputs.storyBounds()));
        } catch (final IllegalArgumentException
                | ArithmeticException
                | java.time.DateTimeException refused) {
            throw inputsRefused();
        }
    }

    private static WorkRefusal inputsRefused() {
        return WorkRefusal.invalidSettings(
                "The plan's inputs name issueOrder, subAgents, wip, end, usage, storyBounds and"
                        + " the revision seen, each in its shape.");
    }

    private static @Nullable List<String> issues(final @Nullable List<@Nullable String> sent) {
        return sent == null ? null : sent.stream().map(Objects::requireNonNull).toList();
    }

    /** A whole number of at least {@code least}, as a long. */
    private static @Nullable Long number(final @Nullable Long number, final long least) {
        if (number != null && number < least) {
            throw new IllegalArgumentException("not a count");
        }
        return number;
    }

    /** A whole number of at least {@code least} that fits an int. */
    private static @Nullable Integer count(final @Nullable Long number, final long least) {
        final @Nullable Long count = number(number, least);
        return count == null ? null : Math.toIntExact(count);
    }

    private static <T> @Nullable Map<String, T> counts(
            final @Nullable Map<String, @Nullable Long> sent,
            final Function<@Nullable Long, @Nullable T> as) {
        if (sent == null) {
            return null;
        }
        final Map<String, T> counts = new LinkedHashMap<>();
        sent.forEach((name, count) -> counts.put(name, Objects.requireNonNull(as.apply(count))));
        return counts;
    }

    private static @Nullable Map<String, Bounds.StoryBound> bounds(
            final @Nullable Map<String, PlanStoryBound.@Nullable Draft> sent) {
        if (sent == null) {
            return null;
        }
        final Map<String, Bounds.StoryBound> bounds = new LinkedHashMap<>();
        sent.forEach(
                (story, given) -> {
                    final PlanStoryBound.Draft bound = Objects.requireNonNull(given);
                    bounds.put(
                            story,
                            new Bounds.StoryBound(
                                    Objects.requireNonNull(count(bound.issues(), 0)),
                                    Objects.requireNonNull(count(bound.minutes(), 0))));
                });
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

    /** The revision a body's {@code seen} names. */
    private static long revision(
            final SentBody.Draft<?> body, final PlanSeen.@Nullable Draft seen) {
        final Long revision = seen == null ? null : seen.revision();
        if (revision == null || revision < 1 || body.unknown("seen")) {
            throw WorkRefusal.invalidSettings("The call names the plan's revision seen.");
        }
        return revision;
    }
}
