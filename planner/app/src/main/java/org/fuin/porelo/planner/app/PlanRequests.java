package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.ReportTaking;
import org.fuin.porelo.planner.core.ResultTaking;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.ShownRun;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkProposal;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.PassOver;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.core.work.WorkInputs;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Strict, bounded bodies of the plans' and runs' operations; the window's facts are choices to
 * validate, never prompt input.
 */
public final class PlanRequests {

    private PlanRequests() {}

    /**
     * A target state for a recomputed work proposal.
     *
     * @param to the working state
     * @param issues the story's issues the work is for, or null for the story's own
     */
    public record Proposal(
            String to, @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable List<String> issues) {}

    /** The exact work body emitted by the window, with absent overrides preserved. */
    public record Request(
            String project,
            String story,
            String to,
            String mode,
            Basis seen,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable List<Repository> repositories,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String comment,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Number readingRounds,
            @JsonInclude(JsonInclude.Include.NON_NULL)
                    @Nullable List<IssueLimit> issueReadingRounds,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable List<String> issues,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String replaces,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable PassOver passOver,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String findings) {}

    /**
     * The body of a stop, read by hand: empty, or the run the window saw with what it showed of it.
     *
     * @param run the run, or null for whichever stands
     * @param tasks the tasks at work the person was shown, or null
     * @param offers the offers not yet started they were shown, or null
     * @param move the moves the run is stopped for, or null
     */
    public record StopRequest(
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String run,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable List<String> tasks,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable List<String> offers,
            @JsonInclude(JsonInclude.Include.NON_NULL) BoardController.@Nullable MovesBody move) {}

    /**
     * A repository's work as the window sends it back, read by hand so an unknown role or choice is
     * refused by the core after the check of the versions seen.
     *
     * @param repository the repository
     * @param issues the proposal's issues in order
     * @param main the main's identity, brief and choice
     * @param subAgents each helper's facts and choice
     */
    public record Repository(
            String repository, List<String> issues, Main main, List<Assignment> subAgents) {}

    /**
     * The main as the window sends it back, with the effort chosen, null for none.
     *
     * @param name its name
     * @param role its role, the work rules' role of the name sent back; the rest of the role sent
     *     back is the planner's own and is never taken
     * @param agent its agent
     * @param model its model
     * @param brief its brief
     * @param effort the effort chosen, or null
     * @param chosenBy where the rule's choice came from, never taken from the window
     * @param offered the agents the rule offers, never taken from the window
     */
    public record Main(
            String name,
            Role role,
            String agent,
            String model,
            String brief,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String effort,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String chosenBy,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable List<Offer> offered) {}

    /**
     * An agent the rule offers, with its model, as a window may send it back.
     *
     * @param agent the agent
     * @param model its model
     */
    public record Offer(String agent, String model) {}

    /**
     * A helper as the window sends it back, with its KEEP, CHANGE or DROP choice.
     *
     * @param id its id
     * @param issue its issue
     * @param name its name
     * @param kind its kind, the planner's word for a helper
     * @param agent its agent
     * @param model its model
     * @param workingState its working state
     * @param brief its brief
     * @param choice the choice
     * @param effort the effort chosen, or null
     * @param chosenBy where the rule's choice came from, never taken from the window
     */
    public record Assignment(
            String id,
            String issue,
            String name,
            String kind,
            String agent,
            String model,
            String workingState,
            String brief,
            String choice,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String effort,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String chosenBy) {}

    /** The pattern of a run's id, as the planner draws it. */
    private static final java.util.regex.Pattern RUN =
            java.util.regex.Pattern.compile(
                    "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** An explicitly supplied reading bound, kept numeric until core validation. */
    public record IssueLimit(String issue, Number rounds) {}

    /**
     * The checked lifecycle request; ended is present only for ENDED, landed only for LANDED.
     *
     * @param offer the offer
     * @param event the event
     * @param container the task's container, absent for REFUSED
     * @param machine the machine's name as the person sees it
     * @param ended Porelo's end record
     * @param landed where a build's work landed after its end
     * @param refusal what Porelo refused a Start with, present only for REFUSED, which names no
     *     container
     */
    public record TaskEventRequest(
            String offer,
            String event,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String container,
            String machine,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable TaskEnded ended,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable List<NextStep.Landing> landed,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable TaskRefusal refusal) {}

    /**
     * Porelo's refusal of a Start, as the window reports it.
     *
     * @param name Porelo's name for the refusal
     * @param parameters the refusal's parameters
     * @param detail Porelo's words
     */
    public record TaskRefusal(
            String name, java.util.Map<String, String> parameters, String detail) {}

    /**
     * Porelo's ended record with no outcome invented by the window.
     *
     * @param at when the task ended
     * @param finished whether the agent finished
     * @param why why it ended
     * @param answer the agent's answer
     * @param unpushed the commits not pushed
     * @param landed where the work landed, copied from Porelo's task row; absent while it waits at
     *     the gate
     * @param outcome the outcome the task declared, copied from Porelo's end record; absent when it
     *     declared none
     * @param neverLands why the planner settled that the work never lands; set by the planner
     *     alone, so a report that names it is refused
     */
    public record TaskEnded(
            String at,
            boolean finished,
            String why,
            String answer,
            int unpushed,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable List<NextStep.Landing> landed,
            @JsonInclude(JsonInclude.Include.NON_NULL) WorkEnds.@Nullable Declared outcome,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String neverLands) {}

    /**
     * One choice against a completed, stopped reading.
     *
     * @param story the story
     * @param round the round the person saw
     * @param choice the choice
     * @param comment the person's words
     * @param seen the versions the person saw
     * @param mode a rework's mode, given with agent and model or not at all
     * @param agent a rework's agent
     * @param model a rework's model
     */
    public record ReadingRequest(
            String story,
            int round,
            String choice,
            String comment,
            Basis seen,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String mode,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String agent,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String model) {

        /**
         * The rework's settings.
         *
         * @return the settings, or null for the Reworking rule's first mode and model
         */
        NextStep.@Nullable Settings settings() {
            return mode == null || agent == null || model == null
                    ? null
                    : new NextStep.Settings(mode, agent, model);
        }
    }

    private static final String NO_IDEA = "The report's text is no idea.";

    /**
     * Reads the text of a task's idea report strictly: one JSON object in the idea format, read as
     * {@link TrackerRequests#idea(JsonNode, List)} reads it; a refusal names the field, never
     * repeats the text.
     *
     * @param text the report's text, checked as a report's text before
     * @return the idea and the faults of its shape
     * @throws WorkRefusal {@code IdeaRefused} for a text that is no JSON object
     */
    static ReportTaking.Read ideaText(final String text) {
        final JsonNode idea;
        try {
            idea = RequestBodies.object(text);
        } catch (final WorkRefusal invalid) {
            throw noIdea("text: The text must be one JSON object in the idea format.");
        }
        final List<String> shape = new ArrayList<>();
        final NewIdeas.Idea read = TrackerRequests.idea(idea, shape);
        return new ReportTaking.Read(read, shape);
    }

    /**
     * Reads the bytes of a stage's result file Porelo handed as a hand-in, strictly: one JSON
     * object, a member of the wrong type arriving as an empty text or zero and a member the format
     * does not name as a fault of its shape, so the core names every fault by its field and nothing
     * handed is repeated. Bytes that are no JSON object are a missing result, unreadable.
     *
     * @param bytes the file's bytes
     * @return the hand-in
     */
    static HandedResults.HandIn resultFromBytes(final byte[] bytes) {
        final JsonNode body;
        try {
            body = RequestBodies.object(bytes);
        } catch (final WorkRefusal invalid) {
            return new HandedResults.HandIn(null, ResultTaking.UNREADABLE, List.of());
        }
        final List<String> shape = new ArrayList<>();
        final HandedResults.File file = resultFile(body, shape);
        return new HandedResults.HandIn(file, null, shape);
    }

    private static HandedResults.File resultFile(final JsonNode result, final List<String> shape) {
        if (!Set.of("format", "kind", "issues").containsAll(result.propertyNames())) {
            shape.add("result: It holds a member the result format does not name.");
        }
        List<HandedResults.@Nullable Entry> entries = null;
        final JsonNode items = result.get("issues");
        if (items != null && items.isArray()) {
            entries = new ArrayList<>();
            for (final JsonNode item : items) {
                entries.add(
                        item.isObject()
                                ? resultEntry(item, "issues[" + entries.size() + "]", shape)
                                : null);
            }
        }
        return new HandedResults.File(anyText(result, "format"), anyText(result, "kind"), entries);
    }

    private static HandedResults.Entry resultEntry(
            final JsonNode item, final String at, final List<String> shape) {
        if (!Set.of(
                        "id",
                        "plan",
                        "size",
                        "sizeWhy",
                        "estimateMinutes",
                        "toBeChecked",
                        "findings",
                        "ready",
                        "lacks",
                        "why")
                .containsAll(item.propertyNames())) {
            shape.add(at + ": It holds a member the result format does not name.");
        }
        final JsonNode ready = item.get("ready");
        if (ready != null && !ready.isBoolean()) {
            // Said once here: the entry is taken as not ready, so the check names no second fault
            // of ready; the shape fault refuses the result.
            shape.add(at + ".ready: It must be true or false.");
        }
        final JsonNode minutes = item.get("estimateMinutes");
        return new HandedResults.Entry(
                anyText(item, "id"),
                anyText(item, "plan"),
                anyText(item, "size"),
                anyText(item, "sizeWhy"),
                minutes == null ? null : (long) WholeNumbers.intValue(minutes).orElse(0),
                lines(item, "toBeChecked", at, shape),
                lines(item, "findings", at, shape),
                ready == null ? null : ready.isBoolean() ? ready.asBoolean() : Boolean.FALSE,
                lines(item, "lacks", at, shape),
                anyText(item, "why"));
    }

    /** A text member as sent, an empty text for any other value, or null when absent. */
    private static @Nullable String anyText(final JsonNode node, final String name) {
        final JsonNode value = node.get(name);
        if (value == null) {
            return null;
        }
        return value.isString() ? value.asString() : "";
    }

    /** A list of texts, each other value an empty text, or null when absent. */
    private static @Nullable List<String> lines(
            final JsonNode node, final String name, final String at, final List<String> shape) {
        final JsonNode value = node.get(name);
        if (value == null) {
            return null;
        }
        if (!value.isArray()) {
            shape.add(at + "." + name + ": It must be a list of one-line texts.");
            return List.of();
        }
        final List<String> lines = new ArrayList<>();
        value.forEach(item -> lines.add(item.isString() ? item.asString() : ""));
        return lines;
    }

    private static WorkRefusal noIdea(final String fault) {
        return WorkRefusal.ideaRefused(NO_IDEA, List.of(fault), null);
    }

    /** Reads the versions a work body names, refused as an invalid setting when they are none. */
    private static Basis seenOrRefused(final JsonNode body) {
        final Basis seen = TrackerRequests.seen(body.get("seen"));
        if (seen == null) {
            throw WorkRefusal.invalidSettings();
        }
        return seen;
    }

    static Report event(final JsonNode body) {
        RequestBodies.fields(
                body,
                Set.of("offer", "event", "container", "machine", "ended", "landed", "refusal"));
        final String machine = RequestBodies.text(body, "machine");
        WorkInputs.checkedMachine(machine);
        final Event event;
        try {
            event = Event.valueOf(RequestBodies.text(body, "event"));
        } catch (final IllegalArgumentException invalid) {
            throw WorkRefusal.invalidSettings();
        }
        final boolean refused = event == Event.REFUSED;
        if (refused == body.has("container") || refused != body.has("refusal")) {
            // A refused Start started no container, and every other event names its own.
            throw WorkRefusal.invalidSettings();
        }
        Ended ended = null;
        if (body.has("ended")) {
            final JsonNode end = body.path("ended");
            RequestBodies.fields(
                    end,
                    Set.of("at", "finished", "why", "answer", "unpushed", "landed", "outcome"));
            if (!end.path("finished").isBoolean()) {
                throw WorkRefusal.invalidSettings();
            }
            ended =
                    new Ended(
                            RequestBodies.text(end, "at"),
                            end.path("finished").asBoolean(),
                            RequestBodies.text(end, "why"),
                            RequestBodies.text(end, "answer"),
                            integer(end, "unpushed"),
                            landings(end),
                            declared(end));
        }
        if (body.has("landed") && event != Event.LANDED) {
            throw WorkRefusal.invalidSettings();
        }
        return new Report(
                RequestBodies.text(body, "offer"),
                event,
                refused ? "" : RequestBodies.text(body, "container"),
                machine,
                ended,
                landings(body),
                refused ? startRefusal(body.path("refusal")) : null);
    }

    /** Reads what Porelo refused a Start with, exactly its three names and strings only. */
    private static StartRefusal startRefusal(final JsonNode node) {
        RequestBodies.fields(node, Set.of("name", "parameters", "detail"));
        final JsonNode parameters = node.path("parameters");
        if (!parameters.isObject()) {
            throw WorkRefusal.invalidSettings();
        }
        final Map<String, String> given = new java.util.LinkedHashMap<>();
        for (final String key : parameters.propertyNames()) {
            given.put(key, RequestBodies.text(parameters, key));
        }
        return new StartRefusal(
                RequestBodies.text(node, "name"), given, RequestBodies.text(node, "detail"));
    }

    /** Reads the outcome a task declared, exactly one of its names; none when absent. */
    private static WorkEnds.@Nullable Declared declared(final JsonNode end) {
        if (!end.has("outcome")) {
            return null;
        }
        final String name = RequestBodies.text(end, "outcome");
        for (final WorkEnds.Declared declared : WorkEnds.Declared.values()) {
            if (declared.name().equals(name)) {
                return declared;
            }
        }
        throw WorkRefusal.invalidSettings();
    }

    /** Reads where a task's work landed, each entry exactly its four names; none when absent. */
    private static List<NextStep.Landing> landings(final JsonNode node) {
        if (!node.has("landed")) {
            return List.of();
        }
        final List<NextStep.Landing> landed = new ArrayList<>();
        for (final JsonNode entry : RequestBodies.array(node, "landed")) {
            RequestBodies.fields(entry, Set.of("branch", "ref", "remote", "commit"));
            landed.add(
                    new NextStep.Landing(
                            RequestBodies.text(entry, "branch"),
                            RequestBodies.text(entry, "ref"),
                            RequestBodies.text(entry, "remote"),
                            RequestBodies.text(entry, "commit")));
        }
        return landed;
    }

    static ReadingRequest reading(final JsonNode body) {
        RequestBodies.fields(
                body,
                Set.of("story", "round", "choice", "comment", "seen", "mode", "agent", "model"));
        final String choice = RequestBodies.text(body, "choice");
        try {
            ReadingCycle.Choice.valueOf(choice);
        } catch (final IllegalArgumentException invalid) {
            throw WorkRefusal.invalidSettings();
        }
        // Any one of the settings requires all three, so a part never leaves the rest guessed.
        final boolean settings = body.has("mode") || body.has("agent") || body.has("model");
        return new ReadingRequest(
                RequestBodies.text(body, "story"),
                integer(body, "round"),
                choice,
                RequestBodies.text(body, "comment"),
                seenOrRefused(body),
                settings ? RequestBodies.text(body, "mode") : null,
                settings ? RequestBodies.text(body, "agent") : null,
                settings ? RequestBodies.text(body, "model") : null);
    }

    private static int integer(final JsonNode body, final String name) {
        final OptionalInt number = WholeNumbers.intValue(body.path(name));
        if (number.isEmpty() || number.getAsInt() < 0) {
            throw WorkRefusal.invalidSettings();
        }
        return number.getAsInt();
    }

    static Proposal proposal(final JsonNode body) {
        RequestBodies.fields(body, Set.of("to", "issues"));
        return new Proposal(RequestBodies.text(body, "to"), chosen(body));
    }

    /**
     * The words a discussion of an idea starts from, and whether the caller confirmed its lines
     * that name who asked for them.
     *
     * @param idea the words, checked further by the discussion
     * @param confirm whether the caller confirmed the lines that name who asked for them
     */
    record Discussion(
            String idea, boolean confirm, @Nullable String agent, @Nullable String model) {}

    /**
     * Reads the words a discussion of an idea starts from, and an optional confirm.
     *
     * @param body the request's body
     * @return the words and the confirm
     * @throws WorkRefusal {@code InvalidSettings} for a member unknown or of another kind
     */
    static Discussion idea(final JsonNode body) {
        RequestBodies.fields(body, Set.of("idea", "confirm", "agent", "model"));
        final JsonNode confirm = body.get("confirm");
        if (confirm != null && !confirm.isBoolean()) {
            throw WorkRefusal.invalidSettings();
        }
        return new Discussion(
                RequestBodies.text(body, "idea"),
                confirm != null && confirm.asBoolean(),
                chosen(body, "agent"),
                chosen(body, "model"));
    }

    static String target(final JsonNode body) {
        return RequestBodies.text(body, "to");
    }

    private static Request requestFields(
            final JsonNode body, final String to, final @Nullable List<Repository> repositories) {
        final List<IssueLimit> overrides;
        if (body.has("issueReadingRounds")) {
            overrides = new ArrayList<>();
            for (final JsonNode limit : RequestBodies.array(body, "issueReadingRounds")) {
                RequestBodies.fields(limit, Set.of("issue", "rounds"));
                overrides.add(
                        new IssueLimit(
                                RequestBodies.text(limit, "issue"), rounds(limit.path("rounds"))));
            }
        } else {
            overrides = null;
        }
        return new Request(
                RequestBodies.text(body, "project"),
                RequestBodies.text(body, "story"),
                to,
                RequestBodies.text(body, "mode"),
                seenOrRefused(body),
                repositories,
                body.has("comment") ? RequestBodies.text(body, "comment") : null,
                body.has("readingRounds") ? rounds(body.path("readingRounds")) : null,
                overrides,
                chosen(body),
                body.has("replaces") ? run(body, "replaces") : null,
                body.has("passOver") ? passOver(body.path("passOver")) : null,
                body.has("findings") ? findings(body) : null);
    }

    /** Reads the person's findings, refused over the most a rework takes. */
    private static String findings(final JsonNode body) {
        final String findings = RequestBodies.text(body, "findings");
        if (findings.codePointCount(0, findings.length()) > WorkOrder.MOST_FINDINGS) {
            throw WorkRefusal.invalidSettings();
        }
        return findings;
    }

    /** Reads a run's id, refused unless it has the form the planner draws. */
    private static String run(final JsonNode node, final String name) {
        final String run = RequestBodies.text(node, name);
        if (!RUN.matcher(run).matches()) {
            throw WorkRefusal.invalidSettings();
        }
        return run;
    }

    /** Reads the reason a Start passes over, each field checked before it is used. */
    private static PassOver passOver(final JsonNode node) {
        if (!node.isObject()
                || !Set.of("issue", "reason", "run").equals(Set.copyOf(node.propertyNames()))) {
            throw WorkRefusal.invalidSettings();
        }
        final String issue = RequestBodies.text(node, "issue");
        try {
            Ids.issue(issue);
        } catch (final IllegalArgumentException malformed) {
            throw WorkRefusal.invalidSettings();
        }
        final String reason = RequestBodies.text(node, "reason");
        if (!WorkRun.PASSABLE.contains(reason)) {
            throw WorkRefusal.invalidSettings();
        }
        return new PassOver(issue, reason, run(node, "run"));
    }

    /**
     * What a Start names of the run standing.
     *
     * @param request the checked request
     * @return the run it replaces and the reason it passes over
     */
    static Start start(final Request request) {
        return new Start(request.replaces(), request.passOver());
    }

    /**
     * A stop's body.
     *
     * @param shown what the person saw of the run
     * @param move the moves the run is stopped for, or null for none
     */
    record Stop(ShownRun shown, BoardController.@Nullable MovesBody move) {}

    /** What a stop's body holds. */
    private static final Set<String> STOP_MEMBERS = Set.of("run", "tasks", "offers", "move");

    /** What a batch of moves beside a stop may hold; a key of its save is passed over. */
    private static final Set<String> MOVE_MEMBERS =
            Set.of("seen", "moves", "digest", "confirm", "requestKey");

    /**
     * Reads a stop's body: empty, or an object naming the run the person saw, and beside it what
     * they saw of it and the moves it is stopped for.
     *
     * @param request the request
     * @return the stop asked for
     */
    static Stop stop(final HttpServletRequest request) {
        final byte[] bytes = RequestBodies.readBytes(request, AccessFilter.MOST_TEXT_BODY);
        if (bytes.length == 0) {
            return new Stop(new ShownRun(null, null, null), null);
        }
        final JsonNode body = RequestBodies.object(bytes);
        RequestBodies.fields(body, STOP_MEMBERS);
        if (!body.has("run") && !body.isEmpty()) {
            throw WorkRefusal.invalidSettings();
        }
        final ShownRun shown =
                new ShownRun(
                        body.has("run") ? run(body, "run") : null,
                        shown(body, "tasks"),
                        shown(body, "offers"));
        if (!body.has("move")) {
            return new Stop(shown, null);
        }
        final JsonNode move = body.path("move");
        RequestBodies.fields(move, MOVE_MEMBERS);
        return new Stop(
                shown,
                RequestBodies.bound(
                        ((ObjectNode) move).without("requestKey"),
                        BoardController.MovesBody.class));
    }

    /** Reads the held save a run is asked to save again. */
    static String save(final String project, final JsonNode body) {
        RequestBodies.fields(body, Set.of("save"));
        final JsonNode save = body.path("save");
        if (!save.isString()) {
            throw WorkRefusal.invalidSettings();
        }
        return HeldSavesController.saveId(project, save.stringValue());
    }

    /** Reads what a person was shown of a run, or null when the body does not name it. */
    private static @Nullable List<String> shown(final JsonNode body, final String name) {
        if (!body.has(name)) {
            return null;
        }
        final JsonNode list = RequestBodies.array(body, name);
        if (list.size() > MOST_CHOSEN) {
            throw WorkRefusal.invalidSettings();
        }
        final List<String> shown = new ArrayList<>();
        for (final JsonNode each : list) {
            if (!each.isString()) {
                throw WorkRefusal.invalidSettings();
            }
            shown.add(each.asString());
        }
        return shown;
    }

    /**
     * Reads the issues a person chose for the work: when present, one to {@value #MOST_CHOSEN}
     * issue identifiers, each once; null when absent.
     */
    private static @Nullable List<String> chosen(final JsonNode body) {
        if (!body.has("issues")) {
            return null;
        }
        final JsonNode list = RequestBodies.array(body, "issues");
        if (list.isEmpty() || list.size() > MOST_CHOSEN) {
            throw WorkRefusal.invalidSettings();
        }
        final List<String> issues = new ArrayList<>();
        for (final JsonNode issue : list) {
            if (!issue.isString()) {
                throw WorkRefusal.invalidSettings();
            }
            try {
                Ids.issue(issue.asString());
            } catch (final IllegalArgumentException malformed) {
                throw WorkRefusal.invalidSettings();
            }
            if (issues.contains(issue.asString())) {
                throw WorkRefusal.invalidSettings();
            }
            issues.add(issue.asString());
        }
        return issues;
    }

    /** The most issues one request may choose. */
    private static final int MOST_CHOSEN = 1000;

    static WorkOrder.Decision decision(final Request request) {
        final List<Repository> repositories = request.repositories();
        final List<IssueLimit> overrides = request.issueReadingRounds();
        return new WorkOrder.Decision(
                request.mode(),
                request.seen(),
                repositories == null
                        ? null
                        : repositories.stream().map(PlanRequests::coreRepository).toList(),
                request.comment(),
                request.readingRounds(),
                overrides == null
                        ? null
                        : overrides.stream()
                                .map(limit -> new WorkOrder.Limit(limit.issue(), limit.rounds()))
                                .toList(),
                request.issues(),
                request.findings());
    }

    /** Validates a start's transport shape, retaining role names for service resolution. */
    static WorkService.StartBody startBody(final JsonNode body) {
        RequestBodies.fields(
                body,
                Set.of(
                        "project",
                        "story",
                        "to",
                        "mode",
                        "seen",
                        "repositories",
                        "comment",
                        "readingRounds",
                        "issueReadingRounds",
                        "issues",
                        "replaces",
                        "passOver",
                        "findings"));
        final List<WorkService.RepositoryChoice> repositories;
        if (body.has("repositories")) {
            repositories = new ArrayList<>();
            for (final JsonNode repository : RequestBodies.array(body, "repositories")) {
                repositories.add(repositoryChoice(repository));
            }
        } else {
            repositories = null;
        }
        return new WorkService.StartBody(requestFields(body, target(body), null), repositories);
    }

    private record MainChoice(
            String name,
            String role,
            String agent,
            String model,
            String brief,
            @Nullable String effort,
            @Nullable String chosenBy,
            @Nullable List<Offer> offered) {}

    private static WorkService.RepositoryChoice repositoryChoice(final JsonNode node) {
        RequestBodies.fields(node, Set.of("repository", "issues", "main", "subAgents"));
        final List<String> issues = new ArrayList<>();
        for (final JsonNode issue : RequestBodies.array(node, "issues")) {
            if (!issue.isString()) {
                throw WorkRefusal.invalidSettings();
            }
            issues.add(issue.asString());
        }
        final JsonNode main = node.path("main");
        RequestBodies.fields(
                main,
                Set.of("name", "role", "agent", "model", "brief", "effort", "chosenBy", "offered"));
        final String role = RequestBodies.text(main.path("role"), "name");
        final MainChoice worker =
                new MainChoice(
                        RequestBodies.text(main, "name"),
                        role,
                        RequestBodies.text(main, "agent"),
                        RequestBodies.text(main, "model"),
                        RequestBodies.text(main, "brief"),
                        effort(main),
                        chosenBy(main),
                        offered(main));
        final List<Assignment> helpers = new ArrayList<>();
        for (final JsonNode sub : RequestBodies.array(node, "subAgents")) {
            RequestBodies.fields(
                    sub,
                    Set.of(
                            "id",
                            "issue",
                            "name",
                            "kind",
                            "agent",
                            "model",
                            "workingState",
                            "brief",
                            "choice",
                            "effort",
                            "chosenBy"));
            helpers.add(
                    new Assignment(
                            RequestBodies.text(sub, "id"),
                            RequestBodies.text(sub, "issue"),
                            RequestBodies.text(sub, "name"),
                            RequestBodies.text(sub, "kind"),
                            RequestBodies.text(sub, "agent"),
                            RequestBodies.text(sub, "model"),
                            RequestBodies.text(sub, "workingState"),
                            RequestBodies.text(sub, "brief"),
                            RequestBodies.text(sub, "choice"),
                            effort(sub),
                            chosenBy(sub)));
        }
        return new WorkService.RepositoryChoice(
                RequestBodies.text(node, "repository"),
                issues,
                worker.name(),
                worker.role(),
                worker.agent(),
                worker.model(),
                worker.brief(),
                worker.effort(),
                helpers.stream()
                        .map(
                                sub ->
                                        new org.fuin.porelo.planner.core.WorkProposal.Assignment(
                                                sub.id(),
                                                sub.issue(),
                                                sub.name(),
                                                sub.kind(),
                                                sub.agent(),
                                                sub.model(),
                                                sub.workingState(),
                                                sub.brief(),
                                                sub.choice(),
                                                sub.effort(),
                                                ""))
                        .toList());
    }

    private static WorkProposal.Repository coreRepository(final Repository repository) {
        final Main main = repository.main();
        return new WorkProposal.Repository(
                repository.repository(),
                repository.issues(),
                // Where the choice came from is the core's to say; a caller's words are not taken.
                new WorkProposal.Main(
                        main.name(),
                        main.role(),
                        main.agent(),
                        main.model(),
                        main.brief(),
                        main.effort(),
                        ""),
                repository.subAgents().stream()
                        .map(
                                sub ->
                                        new WorkProposal.Assignment(
                                                sub.id(),
                                                sub.issue(),
                                                sub.name(),
                                                sub.kind(),
                                                sub.agent(),
                                                sub.model(),
                                                sub.workingState(),
                                                sub.brief(),
                                                sub.choice(),
                                                sub.effort(),
                                                ""))
                        .toList());
    }

    /** An effort sent back: absent or null for none, else a sound name. */
    private static @Nullable String effort(final JsonNode node) {
        final JsonNode value = node.path("effort");
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isString() || !WorkRule.sound(value.asString())) {
            throw WorkRefusal.invalidSettings();
        }
        return value.asString();
    }

    /** Checks a chosenBy sent back is text; it is the planner's own and is never taken. */
    private static @Nullable String chosenBy(final JsonNode node) {
        final JsonNode value = node.path("chosenBy");
        if (!value.isMissingNode() && !value.isNull() && !value.isString()) {
            throw WorkRefusal.invalidSettings();
        }
        return null;
    }

    /** Checks an offered list sent back is a list; it is the planner's own and is never taken. */
    private static @Nullable List<Offer> offered(final JsonNode node) {
        final JsonNode value = node.path("offered");
        if (!value.isMissingNode() && !value.isNull() && !value.isArray()) {
            throw WorkRefusal.invalidSettings();
        }
        return null;
    }

    /** An agent or model a person chose, absent or a sound name of 1 to 128 code units. */
    private static @Nullable String chosen(final JsonNode node, final String name) {
        if (!node.has(name)) {
            return null;
        }
        final String value = RequestBodies.text(node, name);
        if (!org.fuin.porelo.planner.core.WorkRule.sound(value)) {
            throw WorkRefusal.invalidSettings();
        }
        return value;
    }

    private static Number rounds(final JsonNode node) {
        // Any number is judged by the core after the versions seen, so a changed item is told so.
        if (!node.isNumber()) {
            throw WorkRefusal.invalidSettings();
        }
        return node.isIntegralNumber() ? node.bigIntegerValue() : node.decimalValue();
    }
}
