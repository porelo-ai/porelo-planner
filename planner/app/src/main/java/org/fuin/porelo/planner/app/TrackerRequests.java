package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.NewIssues;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.Workers;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

/** Reads the bodies of the tracker's operations: new issues and ideas, workers, priorities. */
public final class TrackerRequests {

    private TrackerRequests() {}

    /**
     * A new issue's body as the window sends it, each member a text where it is given.
     *
     * @param repository the repository's name
     * @param title the title
     * @param mustBeTrue what must be true
     * @param size the size
     * @param worker who works it
     * @param seen the versions the person saw, or null when the body names none
     * @param proposedBy what proposed it in the caller's own words, a task's name, or null
     * @param priority its priority, or null
     * @param story the story it is hung into, or null
     * @param state its initial state, or null
     * @param confirm whether the warnings of the move to state are confirmed
     * @param labels its topic labels, in the order of {@link TopicLabels#NAMES}; none when left out
     * @param estimateMinutes its estimate in minutes, or null for none
     */
    public record IssueRequest(
            @Nullable String repository,
            @Nullable String title,
            @Nullable String mustBeTrue,
            @Nullable String size,
            @Nullable String worker,
            @Nullable Basis seen,
            @Nullable String proposedBy,
            @Nullable String priority,
            @Nullable String story,
            @Nullable String state,
            boolean confirm,
            List<String> labels,
            @Nullable Integer estimateMinutes) {

        /** A request that names no estimate. */
        public IssueRequest(
                final @Nullable String repository,
                final @Nullable String title,
                final @Nullable String mustBeTrue,
                final @Nullable String size,
                final @Nullable String worker,
                final @Nullable Basis seen,
                final @Nullable String proposedBy,
                final @Nullable String priority,
                final @Nullable String story,
                final @Nullable String state,
                final boolean confirm,
                final List<String> labels) {
            this(
                    repository,
                    title,
                    mustBeTrue,
                    size,
                    worker,
                    seen,
                    proposedBy,
                    priority,
                    story,
                    state,
                    confirm,
                    labels,
                    null);
        }
    }

    private static final Set<String> ISSUE_MEMBERS =
            Set.of(
                    "repository",
                    "title",
                    "mustBeTrue",
                    "size",
                    "worker",
                    "seen",
                    "proposedBy",
                    "priority",
                    "story",
                    "state",
                    "confirm",
                    "labels",
                    "estimateMinutes");

    /**
     * Reads an idea's story object as {@link #idea(JsonNode, List)} reads it.
     *
     * @param story the story's member, of any type
     * @param shape takes the faults of the story's shape, each by its field
     * @return the story, or null when the member is no object
     */
    static NewIdeas.@Nullable Story story(final JsonNode story, final List<String> shape) {
        if (!story.isObject()) {
            return null;
        }
        known(story, Set.of("title", "gain", "test", "priority"), "story", shape);
        return new NewIdeas.Story(
                textOrNull(story, "title"),
                textOrNull(story, "gain"),
                textOrNull(story, "test"),
                textOrNull(story, "priority"));
    }

    /**
     * Reads an idea object: a member of the wrong type arrives as null or an empty text, and a
     * member the idea format does not name as a fault of its shape, so the core names every fault
     * by its field and nothing sent is repeated.
     *
     * @param idea the idea object
     * @param shape takes the faults of the idea's shape, each by its field
     * @return the idea
     */
    static NewIdeas.Idea idea(final JsonNode idea, final List<String> shape) {
        known(idea, Set.of("story", "issues"), "idea", shape);
        final NewIdeas.Story readStory = story(idea.path("story"), shape);
        final List<NewIdeas.@Nullable Issue> issues = new ArrayList<>();
        final JsonNode items = idea.path("issues");
        if (items.isArray()) {
            for (final JsonNode item : items) {
                if (!item.isObject()) {
                    issues.add(null);
                    continue;
                }
                known(
                        item,
                        Set.of("repository", "title", "mustBeTrue", "size", "worker"),
                        "issues[" + issues.size() + "]",
                        shape);
                final JsonNode size = item.get("size");
                issues.add(
                        new NewIdeas.Issue(
                                textOrNull(item, "repository"),
                                textOrNull(item, "title"),
                                textOrNull(item, "mustBeTrue"),
                                size == null ? null : size.isString() ? size.asString() : "",
                                textOrNull(item, "worker")));
            }
        }
        return new NewIdeas.Idea(readStory, issues);
    }

    // A member's name was sent, so the fault names only where it stands.
    private static void known(
            final JsonNode node,
            final Set<String> names,
            final String field,
            final List<String> shape) {
        if (!names.containsAll(node.propertyNames())) {
            shape.add(field + ": It holds a member the idea format does not name.");
        }
    }

    private static @Nullable String textOrNull(final JsonNode node, final String name) {
        final JsonNode value = node.get(name);
        return value != null && value.isString() ? value.asString() : null;
    }

    /**
     * An issue's new worker as the window sends it.
     *
     * @param worker who is to work it
     * @param seen the versions the person saw
     */
    public record WorkerRequest(Worker worker, Basis seen) {}

    private static final Set<String> WORKER_MEMBERS = Set.of("worker", "seen");

    /**
     * A story's new priority as the window sends it.
     *
     * @param priority the priority it is to have, one of the five
     * @param seen the versions the person saw
     */
    public record PriorityRequest(String priority, Basis seen) {}

    private static final Set<String> PRIORITY_MEMBERS = Set.of("priority", "seen");

    /** The most versions one write's {@code seen} may name, as the description bounds it. */
    static final int MOST_SEEN = 2000;

    /** An item's version as the description gives it. */
    private static final java.util.regex.Pattern VERSION =
            java.util.regex.Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");

    /**
     * Reads the versions a person saw: one JSON object of at most {@value #MOST_SEEN} members, each
     * named by an issue's or a story's id and holding a version; an empty object is a write without
     * targets.
     *
     * @param node the member, or null when it is missing
     * @return the versions, or null for a member that is none or names too many
     */
    static @Nullable Basis seen(final @Nullable JsonNode node) {
        if (node == null || !node.isObject() || node.size() > MOST_SEEN) {
            return null;
        }
        final Map<String, Version> items = new java.util.LinkedHashMap<>();
        for (final Map.Entry<String, JsonNode> entry : node.properties()) {
            final JsonNode version = entry.getValue();
            if (!itemId(entry.getKey())
                    || !version.isString()
                    || !VERSION.matcher(version.asString()).matches()) {
                return null;
            }
            items.put(entry.getKey(), new Version(version.asString()));
        }
        return new Basis(items);
    }

    /**
     * Reads the versions a person saw from a body bound as a map, of at most {@value #MOST_SEEN}
     * entries.
     *
     * @param seen the member, or null when it is missing
     * @return the versions, or null for a member that is none or names too many
     */
    static @Nullable Basis seen(final @Nullable Map<String, String> seen) {
        if (seen == null || seen.size() > MOST_SEEN) {
            return null;
        }
        final Map<String, Version> items = new java.util.LinkedHashMap<>();
        for (final Map.Entry<String, String> entry : seen.entrySet()) {
            final String version = entry.getValue();
            if (!itemId(entry.getKey()) || version == null || !VERSION.matcher(version).matches()) {
                return null;
            }
            items.put(entry.getKey(), new Version(version));
        }
        return new Basis(items);
    }

    /** Whether a text is an issue's or a story's id of either store's form. */
    private static boolean itemId(final String id) {
        try {
            Ids.issue(id);
            return true;
        } catch (final IllegalArgumentException notAnIssue) {
            try {
                Ids.story(id);
                return true;
            } catch (final IllegalArgumentException notAStory) {
                return false;
            }
        }
    }

    /**
     * Reads a new issue's body strictly: at most 1048576 bytes, one JSON object, no other member,
     * each member a text; a refusal never repeats what was sent.
     *
     * @param request the request
     * @return the body's members
     * @throws Moves.Refused {@code IssueNotAllowed} for a body that is no new issue
     */
    static IssueRequest issue(final HttpServletRequest request) {
        final JsonNode body;
        try {
            body = RequestBodies.read(request, AccessFilter.MOST_LARGE_BODY);
        } catch (final WorkRefusal invalid) {
            throw NewIssues.refused("", "The body is no new issue.");
        }
        if (!ISSUE_MEMBERS.containsAll(body.propertyNames())) {
            throw NewIssues.refused("", "The body is no new issue.");
        }
        if (body.has("confirm") && !body.get("confirm").isBoolean()) {
            throw NewIssues.refused("confirm", "The member confirm is no boolean.");
        }
        return new IssueRequest(
                member(body, "repository"),
                member(body, "title"),
                member(body, "mustBeTrue"),
                member(body, "size"),
                member(body, "worker"),
                body.has("seen") ? seenOrIssueRefused(body) : null,
                member(body, "proposedBy"),
                member(body, "priority"),
                member(body, "story"),
                member(body, "state"),
                body.has("confirm") && body.get("confirm").asBoolean(),
                newLabels(body),
                newEstimate(body));
    }

    /**
     * A new issue's estimate: minutes within the bounds an update of its fields takes, or none when
     * left out or null.
     */
    private static @Nullable Integer newEstimate(final JsonNode body) {
        final JsonNode value = body.get("estimateMinutes");
        if (value == null || value.isNull()) {
            return null;
        }
        final OptionalInt minutes = WholeNumbers.intValue(value);
        if (minutes.isEmpty()
                || minutes.getAsInt() < 1
                || minutes.getAsInt() > Fields.MOST_ESTIMATE) {
            throw NewIssues.refused(
                    "estimateMinutes",
                    "The estimate must be a whole number of 1 to "
                            + Fields.MOST_ESTIMATE
                            + " minutes, or null.");
        }
        return minutes.getAsInt();
    }

    /**
     * A new issue's topic labels: an array of the topic labels, each once; a refusal never repeats
     * what was sent.
     */
    private static List<String> newLabels(final JsonNode body) {
        if (!body.has("labels")) {
            return List.of();
        }
        final JsonNode value = body.get("labels");
        final List<String> labels = new ArrayList<>();
        boolean texts = value.isArray();
        if (texts) {
            for (final JsonNode label : value) {
                texts &= label.isString();
                labels.add(label.isString() ? label.asString() : "");
            }
        }
        if (!texts || TopicLabels.refused(labels) != null) {
            throw NewIssues.refused(
                    "labels", "The labels must be topic or platform labels, each named once.");
        }
        return TopicLabels.topic(labels);
    }

    private static Basis seenOrIssueRefused(final JsonNode body) {
        final Basis seen = seen(body.get("seen"));
        if (seen == null) {
            throw NewIssues.refused(
                    "seen", "The member seen holds no versions by item id, or more than 2000.");
        }
        return seen;
    }

    /**
     * Reads an issue's new worker strictly: at most 65536 bytes, one JSON object with exactly a
     * worker the contract names and the versions seen; a refusal never repeats what was sent.
     *
     * @param request the request
     * @param issue the issue's checked id, which a refusal names
     * @return the worker and the versions seen
     * @throws Moves.Refused {@code MoveNotAllowed} for a body that is no worker change
     */
    static WorkerRequest worker(final HttpServletRequest request, final String issue) {
        final JsonNode body;
        try {
            body = RequestBodies.read(request);
        } catch (final WorkRefusal invalid) {
            throw Workers.refused(issue, "The body is no worker change.");
        }
        final Basis seen = seen(body.get("seen"));
        if (!WORKER_MEMBERS.equals(Set.copyOf(body.propertyNames())) || seen == null) {
            throw Workers.refused(issue, "The body is no worker change.");
        }
        final JsonNode worker = body.get("worker");
        for (final Worker known : Worker.values()) {
            if (worker.isString() && known.name().equals(worker.asString())) {
                return new WorkerRequest(known, seen);
            }
        }
        throw Workers.refused(issue, "The worker must be AGENT or MANUAL.");
    }

    /**
     * Reads a story's new priority strictly: at most 65536 bytes, one JSON object with exactly one
     * of the five priorities and the versions seen; a refusal never repeats what was sent.
     *
     * @param request the request
     * @param story the story's checked id, which a refusal names
     * @return the priority and the versions seen
     * @throws Refusal {@code PriorityNotAllowed} for a body that is no priority change
     */
    static PriorityRequest priority(final HttpServletRequest request, final String story) {
        final JsonNode body;
        try {
            body = RequestBodies.read(request);
        } catch (final WorkRefusal invalid) {
            throw priorityRefused(story, "The body is no priority change.");
        }
        final Basis seen = seen(body.get("seen"));
        if (!PRIORITY_MEMBERS.equals(Set.copyOf(body.propertyNames())) || seen == null) {
            throw priorityRefused(story, "The body is no priority change.");
        }
        final JsonNode priority = body.get("priority");
        if (!priority.isString() || !Story.PRIORITIES.contains(priority.asString())) {
            throw priorityRefused(
                    story, "The priority must be Highest, High, Medium, Low or Lowest.");
        }
        return new PriorityRequest(priority.asString(), seen);
    }

    private static Refusal priorityRefused(final String story, final String reason) {
        return new Refusal(
                "PriorityNotAllowed", HttpStatus.BAD_REQUEST, reason, Map.of("story", story));
    }

    private static @Nullable String member(final JsonNode body, final String name) {
        if (!body.has(name)) {
            return null;
        }
        final JsonNode value = body.get(name);
        if (value == null || !value.isString()) {
            throw NewIssues.refused(name, "The member " + name + " must be a text.");
        }
        return value.asString();
    }
}
