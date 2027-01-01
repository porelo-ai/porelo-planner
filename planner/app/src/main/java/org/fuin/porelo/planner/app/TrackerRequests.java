package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.contracts.planner.Idea;
import org.fuin.porelo.contracts.planner.IdeaIssue;
import org.fuin.porelo.contracts.planner.IdeaStory;
import org.fuin.porelo.contracts.planner.IdeaWorker;
import org.fuin.porelo.contracts.planner.NewIssueRequest;
import org.fuin.porelo.contracts.planner.Priority;
import org.fuin.porelo.contracts.planner.Size;
import org.fuin.porelo.contracts.planner.StoryRequest;
import org.fuin.porelo.contracts.planner.TopicLabel;
import org.fuin.porelo.contracts.planner.Worker;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.NewIssues;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.Workers;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.Version;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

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

        /** The same request with the issue in a state, or null for the workflow's first. */
        IssueRequest in(final @Nullable String placed) {
            return new IssueRequest(
                    repository,
                    title,
                    mustBeTrue,
                    size,
                    worker,
                    seen,
                    proposedBy,
                    priority,
                    story,
                    placed,
                    confirm,
                    labels,
                    estimateMinutes);
        }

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

    /**
     * Turns a new story as sent into the core's: a member that could not be read is absent, so the
     * core names it by its field and nothing sent is repeated.
     *
     * @param story the story as read, or null when it is no object
     * @return the story, or null
     */
    static NewIdeas.@Nullable Story story(final IdeaStory.@Nullable Draft story) {
        if (story == null) {
            return null;
        }
        final Priority priority = story.priority();
        return new NewIdeas.Story(
                story.title(),
                story.gain(),
                story.test(),
                priority == null ? null : priority.text());
    }

    /**
     * Turns an idea as sent into the core's, as {@link #story} does; an issue that is no object
     * keeps its place.
     *
     * @param body the body the idea is part of
     * @param idea the idea as read
     * @return the idea
     */
    static NewIdeas.Idea idea(
            final SentBody.Draft<StoryRequest.Draft> body, final Idea.Draft idea) {
        final List<NewIdeas.@Nullable Issue> issues = new ArrayList<>();
        final List<IdeaIssue.@Nullable Draft> items = idea.issues();
        if (items != null) {
            for (final IdeaIssue.@Nullable Draft item : items) {
                if (item == null) {
                    issues.add(null);
                    continue;
                }
                final Size size = item.size();
                final IdeaWorker worker = item.worker();
                issues.add(
                        new NewIdeas.Issue(
                                item.repository(),
                                item.title(),
                                item.mustBeTrue(),
                                size != null
                                        ? size.text()
                                        // One given and not read is refused, one left out is not.
                                        : body.holds("idea.issues[" + issues.size() + "].size")
                                                ? ""
                                                : null,
                                worker == null ? null : worker.text()));
            }
        }
        return new NewIdeas.Idea(story(idea.story()), issues);
    }

    /**
     * Names each part of a new story that holds a member the idea format does not name; the
     * member's name was sent, so the fault names only where it stands.
     *
     * @param unknown the places holding such a member
     * @param places the places looked at, in the order they are named
     * @return the faults, each by its field
     */
    static List<String> shape(final Set<String> unknown, final Map<String, String> places) {
        final List<String> shape = new ArrayList<>();
        places.forEach(
                (place, field) -> {
                    if (unknown.contains(place)) {
                        shape.add(field + ": It holds a member the idea format does not name.");
                    }
                });
        return shape;
    }

    /**
     * An issue's new worker as the window sends it.
     *
     * @param worker who is to work it
     * @param seen the versions the person saw
     */
    public record WorkerRequest(org.fuin.porelo.planner.store.Worker worker, Basis seen) {}

    /**
     * A story's new priority as the window sends it.
     *
     * @param priority the priority it is to have, one of the five
     * @param seen the versions the person saw
     */
    public record PriorityRequest(String priority, Basis seen) {}

    /** The most versions one write's {@code seen} may name, as the description bounds it. */
    static final int MOST_SEEN = 2000;

    /** An item's version as the description gives it. */
    private static final java.util.regex.Pattern VERSION =
            java.util.regex.Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");

    /**
     * Reads the versions a person saw from what was read of them, of at most {@value #MOST_SEEN}
     * entries.
     *
     * @param seen the member, or null when it is missing
     * @return the versions, or null for a member that is none or names too many
     */
    static @Nullable Basis seen(final @Nullable Map<String, @Nullable String> seen) {
        if (seen == null || seen.size() > MOST_SEEN) {
            return null;
        }
        final Map<String, Version> items = new java.util.LinkedHashMap<>();
        for (final Map.Entry<String, @Nullable String> entry : seen.entrySet()) {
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
     * Reads a new issue's body strictly: at most {@link AccessFilter#MOST_BODY} bytes, one JSON
     * object, no other member, each member a text; a refusal never repeats what was sent.
     *
     * @param request the request
     * @return the body's members
     * @throws Moves.Refused {@code IssueNotAllowed} for a body that is no new issue
     */
    static IssueRequest issue(final HttpServletRequest request) {
        final SentBody.Draft<NewIssueRequest.Draft> body;
        try {
            body = SentBody.of(request, AccessFilter.MOST_BODY).as(NewIssueRequest::readDraft);
        } catch (final WorkRefusal invalid) {
            throw NewIssues.refused("", "The body is no new issue.");
        }
        if (body.unknown("")) {
            throw NewIssues.refused("", "The body is no new issue.");
        }
        final NewIssueRequest.Draft read = body.read();
        final Boolean confirm = read.confirm();
        if (body.holds("confirm") && confirm == null) {
            throw NewIssues.refused("confirm", "The member confirm is no boolean.");
        }
        final Size size = read.size();
        final Worker worker = read.worker();
        final Priority priority = read.priority();
        return new IssueRequest(
                text(body, "repository", read.repository()),
                text(body, "title", read.title()),
                text(body, "mustBeTrue", read.mustBeTrue()),
                text(body, "size", size == null ? null : size.text()),
                text(body, "worker", worker == null ? null : worker.text()),
                body.holds("seen") ? seenOrIssueRefused(read.seen()) : null,
                text(body, "proposedBy", read.proposedBy()),
                text(body, "priority", priority == null ? null : priority.text()),
                text(body, "story", read.story()),
                text(body, "state", read.state()),
                Boolean.TRUE.equals(confirm),
                newLabels(body, read.labels()),
                newEstimate(body, read.estimateMinutes()));
    }

    /**
     * A new issue's estimate: minutes within the bounds an update of its fields takes, or none when
     * left out or null.
     */
    private static @Nullable Integer newEstimate(
            final SentBody.Draft<NewIssueRequest.Draft> body, final @Nullable Long minutes) {
        if (minutes == null && !body.wrong("estimateMinutes")) {
            return null;
        }
        if (minutes == null || minutes < 1 || minutes > Fields.MOST_ESTIMATE) {
            throw NewIssues.refused(
                    "estimateMinutes",
                    "The estimate must be a whole number of 1 to "
                            + Fields.MOST_ESTIMATE
                            + " minutes, or null.");
        }
        return minutes.intValue();
    }

    /**
     * A new issue's topic labels: a list of the topic labels, each once; a refusal never repeats
     * what was sent.
     */
    private static List<String> newLabels(
            final SentBody.Draft<NewIssueRequest.Draft> body,
            final @Nullable List<@Nullable TopicLabel> sent) {
        if (!body.holds("labels")) {
            return List.of();
        }
        final List<String> labels = new ArrayList<>();
        if (sent != null) {
            sent.forEach(label -> labels.add(label == null ? "" : label.text()));
        }
        if (sent == null || TopicLabels.refused(labels) != null) {
            throw NewIssues.refused(
                    "labels", "The labels must be topic or platform labels, each named once.");
        }
        return TopicLabels.topic(labels);
    }

    private static Basis seenOrIssueRefused(final @Nullable Map<String, @Nullable String> sent) {
        final Basis seen = seen(sent);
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
        final SentBody.Draft<org.fuin.porelo.contracts.planner.WorkerRequest.Draft> body;
        try {
            body =
                    SentBody.of(request, SentBody.MOST)
                            .as(org.fuin.porelo.contracts.planner.WorkerRequest::readDraft);
        } catch (final WorkRefusal invalid) {
            throw Workers.refused(issue, "The body is no worker change.");
        }
        final Basis seen = seen(body.read().seen());
        if (body.missing("worker") || body.unknown("") || seen == null) {
            throw Workers.refused(issue, "The body is no worker change.");
        }
        final Worker worker = body.read().worker();
        if (worker == null) {
            throw Workers.refused(issue, "The worker must be AGENT or MANUAL.");
        }
        return new WorkerRequest(worker(worker), seen);
    }

    /**
     * Turns the contract's worker into the store's.
     *
     * @param worker the worker as sent
     * @return the worker
     */
    static org.fuin.porelo.planner.store.Worker worker(final Worker worker) {
        return switch (worker) {
            case AGENT -> org.fuin.porelo.planner.store.Worker.AGENT;
            case MANUAL -> org.fuin.porelo.planner.store.Worker.MANUAL;
        };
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
        final SentBody.Draft<org.fuin.porelo.contracts.planner.PriorityRequest.Draft> body;
        try {
            body =
                    SentBody.of(request, SentBody.MOST)
                            .as(org.fuin.porelo.contracts.planner.PriorityRequest::readDraft);
        } catch (final WorkRefusal invalid) {
            throw priorityRefused(story, "The body is no priority change.");
        }
        final Basis seen = seen(body.read().seen());
        if (body.missing("priority") || body.unknown("") || seen == null) {
            throw priorityRefused(story, "The body is no priority change.");
        }
        final Priority priority = body.read().priority();
        if (priority == null) {
            throw priorityRefused(
                    story, "The priority must be Highest, High, Medium, Low or Lowest.");
        }
        return new PriorityRequest(priority.text(), seen);
    }

    private static Refusal priorityRefused(final String story, final String reason) {
        return new Refusal(
                "PriorityNotAllowed", HttpStatus.BAD_REQUEST, reason, Map.of("story", story));
    }

    /**
     * A member that must be a text where it is given; one that is none of its member's words is an
     * empty text, which the core refuses as such.
     */
    private static @Nullable String text(
            final SentBody.Draft<NewIssueRequest.Draft> body,
            final String name,
            final @Nullable String read) {
        if (read != null || !body.holds(name)) {
            return read;
        }
        if (body.noSuchWord(name)) {
            return "";
        }
        throw NewIssues.refused(name, "The member " + name + " must be a text.");
    }
}
