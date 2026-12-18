package org.fuin.porelo.planner.app;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TopicLabels;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Reads the bodies of the edits a person keeps the board with strictly, each into its record; a
 * refusal names the member it is about in fixed words and never repeats what was sent.
 */
final class EditRequests {

    private EditRequests() {}

    /**
     * A new story with its issues, as the description names it.
     *
     * @param idea the idea, each member null where it is missing or no text
     * @param seen the versions the caller saw
     * @param confirm true when the caller confirmed the lines that name who asked for them, null
     *     when it did not
     */
    record StoryRequest(
            NewIdeas.Idea idea,
            Basis seen,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Boolean confirm) {}

    /** A body of the call that makes a story, one of the two the description names. */
    sealed interface StoryBody permits NewStory, FromIssues {}

    /**
     * A new story as read: the request and the faults of the idea's shape, each by its field.
     *
     * @param request the request
     * @param shape the members the idea format does not name, by where they stand
     */
    record NewStory(StoryRequest request, List<String> shape) implements StoryBody {}

    /**
     * A new story over issues that stand on the board, as the description names it.
     *
     * @param story the story, each member null where it is missing or no text; null when it is no
     *     object
     * @param existing the issues' checked ids, in the story's order
     * @param seen the versions the caller saw
     * @param confirm true when the caller confirmed the lines that name who asked for them, null
     *     when it did not
     */
    record StoryFromIssuesRequest(
            NewIdeas.@Nullable Story story,
            List<String> existing,
            Basis seen,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Boolean confirm) {}

    /**
     * A new story over issues that stand, as read: the request and the faults of the story's shape.
     *
     * @param request the request
     * @param shape the members the story does not name, by where they stand
     */
    record FromIssues(StoryFromIssuesRequest request, List<String> shape) implements StoryBody {}

    /**
     * An issue's fields as read.
     *
     * @param fields the fields to set
     * @param seen the versions the caller saw
     */
    record FieldsEdit(Fields fields, Basis seen) {}

    /**
     * A story's whole issue list, as the description names it.
     *
     * @param issues the issues' checked ids, in the story's order
     * @param seen the versions the caller saw
     */
    record StoryIssuesRequest(List<String> issues, Basis seen) {}

    /**
     * An issue's whole list of blockers, as the description names it.
     *
     * @param blockedBy the blockers' checked ids
     * @param seen the versions the caller saw
     */
    record BlockedByRequest(List<String> blockedBy, Basis seen) {}

    /**
     * One issue moved to a state, as the description names it.
     *
     * @param issue the issue's checked id
     * @param to the state's name
     * @param reason why the issue is closed, or null for none
     * @param through the states the issue passes before {@code to}, in order, or null for one step
     */
    record StateMoveRequest(
            String issue,
            String to,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String reason,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable List<String> through) {}

    /** The most states a move passes on its way to its target. */
    static final int MOST_THROUGH = 20;

    /**
     * Reads the states a move passes before its target: a list of at most {@link #MOST_THROUGH}
     * states' names.
     *
     * @param value the member's value
     * @return the states in order, or null when the value is no such list
     */
    static @Nullable List<String> through(final JsonNode value) {
        if (!value.isArray() || value.size() > MOST_THROUGH) {
            return null;
        }
        final List<String> states = new ArrayList<>();
        for (final JsonNode state : value) {
            if (!state.isString() || !BoardController.STATE.matcher(state.asString()).matches()) {
                return null;
            }
            states.add(state.asString());
        }
        return List.copyOf(states);
    }

    /**
     * Many issues each moved to a state, as the description names them.
     *
     * @param moves the moves, in the order sent
     */
    record StateMovesRequest(List<StateMoveRequest> moves) {}

    /** The most moves one body holds. */
    static final int MOST_STATE_MOVES = 200;

    /** The most characters a move's reason holds. */
    static final int MOST_STATE_REASON = 2000;

    /**
     * An add of an issue made outside the project, as the description names it.
     *
     * @param issue the issue's checked tracker reference
     * @param seen the versions the caller saw
     */
    record ListRequest(String issue, Basis seen) {}

    /**
     * A comment, as the description names it.
     *
     * @param text the person's text
     */
    record CommentRequest(String text) {}

    /**
     * A story's or an issue's title and named parts as read.
     *
     * @param edit the change
     * @param seen the versions the caller saw
     * @param confirm whether the caller confirmed the lines that name who asked for them
     */
    record TextRequest(TextEdit edit, Basis seen, boolean confirm) {}

    /** The members of an issue's text edit, each naming a part, in the description's order. */
    static final Map<String, TextEdit.Part> ISSUE_PARTS = parts(TextEdit.Kind.ISSUE);

    /** The members of a story's text edit, each naming a part, in the description's order. */
    static final Map<String, TextEdit.Part> STORY_PARTS = parts(TextEdit.Kind.STORY);

    private static final String NO_STORY = "The body is no new story.";

    private static final String SEEN =
            "seen: The versions seen must be an object of at most 2000 versions by item id.";

    /** The members of a new story over issues that stand. */
    private static final Set<String> FROM_ISSUES = Set.of("story", "existing", "seen");

    /**
     * Reads a new story: at most 1048576 bytes with exactly an idea object and the versions seen,
     * or at most 65536 bytes with exactly a story, a list of existing issues' ids and the versions
     * seen.
     *
     * @param request the request
     * @param fromIssuesOffered refuses a body naming existing issues when the store makes no story
     *     from them, before anything else of the body is checked
     * @return the story and the faults of its shape
     * @throws WorkRefusal {@code IdeaRefused} for a body that is no new story
     */
    static StoryBody story(final HttpServletRequest request, final Runnable fromIssuesOffered) {
        final JsonNode body;
        try {
            final byte[] bytes = RequestBodies.readBytes(request, AccessFilter.MOST_LARGE_BODY);
            body = RequestBodies.object(bytes);
            if (body.has("existing") && bytes.length > 65536) {
                throw WorkRefusal.invalidSettings();
            }
        } catch (final WorkRefusal invalid) {
            throw noStory("body: " + NO_STORY);
        }
        if (body.has("existing")) {
            // A store that makes no story from issues refuses the call before its body is judged.
            fromIssuesOffered.run();
        }
        final Set<String> members = new java.util.HashSet<>(body.propertyNames());
        // Either body may confirm the lines that name who asked for them.
        members.remove("confirm");
        final JsonNode confirmed = body.get("confirm");
        if (confirmed != null && !confirmed.isBoolean()) {
            throw noStory("confirm: The member confirm must be a boolean.");
        }
        final boolean confirm = confirmed != null && confirmed.asBoolean();
        if (FROM_ISSUES.equals(members)) {
            return fromIssues(body, confirm);
        }
        if (!Set.of("idea", "seen").equals(members)) {
            throw noStory(
                    "body: The body must hold exactly an idea and seen, or exactly a story,"
                            + " the existing issues and seen.");
        }
        final Basis seen = TrackerRequests.seen(body.get("seen"));
        if (seen == null) {
            throw noStory(SEEN);
        }
        final JsonNode idea = body.get("idea");
        if (!idea.isObject()) {
            throw noStory("idea: The idea must be an object with a story and issues.");
        }
        final List<String> shape = new ArrayList<>();
        return new NewStory(
                new StoryRequest(
                        TrackerRequests.idea(idea, shape), seen, confirm ? Boolean.TRUE : null),
                shape);
    }

    /** Reads a new story over issues that stand, its members known to be exactly those named. */
    private static FromIssues fromIssues(final JsonNode body, final boolean confirm) {
        final Basis seen = TrackerRequests.seen(body.get("seen"));
        if (seen == null) {
            throw noStory(SEEN);
        }
        final JsonNode list = body.get("existing");
        if (!list.isArray() || list.isEmpty() || list.size() > Edits.MOST_ISSUES) {
            throw noStory(
                    "existing: The existing issues must be a list of 1 to "
                            + Edits.MOST_ISSUES
                            + " issues' ids.");
        }
        final List<String> existing = new ArrayList<>();
        for (final JsonNode id : list) {
            try {
                existing.add(Ids.issue(id.isString() ? id.asString() : ""));
            } catch (final IllegalArgumentException invalid) {
                // What was sent is repeated only once it is known to be an issue's id.
                throw noStory("existing[" + existing.size() + "]: The id must be an issue's id.");
            }
        }
        final List<String> shape = new ArrayList<>();
        return new FromIssues(
                new StoryFromIssuesRequest(
                        TrackerRequests.story(body.get("story"), shape),
                        existing,
                        seen,
                        confirm ? Boolean.TRUE : null),
                shape);
    }

    /**
     * Reads an issue's fields: at most 65536 bytes, one JSON object with the versions seen and any
     * of size, estimateMinutes, priority and rank, each of its kind and within its bounds.
     *
     * @param request the request
     * @param issue the issue's checked id, which a refusal names
     * @return the fields and the versions seen
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no change of fields
     */
    static FieldsEdit fields(final HttpServletRequest request, final String issue) {
        final JsonNode body = object(request, issue, RequestBodies::read);
        members(body, issue, Set.of("size", "estimateMinutes", "priority", "rank", "seen"));
        final Basis seen = seen(body, issue);
        final Set<Fields.Field> named = EnumSet.noneOf(Fields.Field.class);
        final String size = text(body, "size", issue, named, Fields.Field.SIZE);
        final Integer estimate =
                number(body, "estimateMinutes", issue, named, Fields.Field.ESTIMATE);
        final String priority = text(body, "priority", issue, named, Fields.Field.PRIORITY);
        final Integer rank = number(body, "rank", issue, named, Fields.Field.RANK);
        try {
            return new FieldsEdit(new Fields(named, size, estimate, priority, rank), seen);
        } catch (final IllegalArgumentException outOfBounds) {
            // Fields' words are fixed and never repeat a value.
            throw Edits.refused(issue, "", String.valueOf(outOfBounds.getMessage()));
        }
    }

    /**
     * Reads a story's whole issue list: at most 65536 bytes, one JSON object with exactly a list of
     * issue ids and the versions seen.
     *
     * @param request the request
     * @param story the story's checked id, which a refusal names
     * @return the list and the versions seen
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no issue list
     */
    static StoryIssuesRequest storyIssues(final HttpServletRequest request, final String story) {
        final JsonNode body = object(request, story, RequestBodies::read);
        members(body, story, Set.of("issues", "seen"));
        exactly(body, story, Set.of("issues", "seen"));
        return new StoryIssuesRequest(
                ids(body, "issues", story, Edits.MOST_ISSUES), seen(body, story));
    }

    /**
     * Reads an add of an issue made outside the project: at most 65536 bytes, one JSON object with
     * exactly an issue's tracker reference and the versions seen; a fixed alias names no issue the
     * tracker holds outside the project, so it is refused as any other id.
     *
     * @param request the request
     * @return the issue and the versions seen
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no such add
     */
    static ListRequest listed(final HttpServletRequest request) {
        final JsonNode body = object(request, "", RequestBodies::read);
        exactly(body, "", Set.of("issue", "seen"));
        final JsonNode issue = body.get("issue");
        if (!issue.isString() || !Ids.isReference(issue.asString())) {
            throw Edits.refused("", "issue", "The issue must be a tracker reference.");
        }
        return new ListRequest(issue.asString(), seen(body, ""));
    }

    /**
     * Reads an issue's whole list of blockers: at most 65536 bytes, one JSON object with exactly a
     * list of issue ids and the versions seen.
     *
     * @param request the request
     * @param issue the issue's checked id, which a refusal names
     * @return the list and the versions seen
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no list of blockers
     */
    static BlockedByRequest blockedBy(final HttpServletRequest request, final String issue) {
        final JsonNode body = object(request, issue, RequestBodies::read);
        members(body, issue, Set.of("blockedBy", "seen"));
        exactly(body, issue, Set.of("blockedBy", "seen"));
        return new BlockedByRequest(
                ids(body, "blockedBy", issue, Edits.MOST_BLOCKERS), seen(body, issue));
    }

    /**
     * Reads many issues' moves: at most 65536 bytes, one JSON object with exactly a list of 1 to
     * 200 moves, each exactly an issue's id and a state's name and at most a reason; a refusal
     * never repeats what was sent.
     *
     * @param request the request
     * @param project the project's checked name, which a refused issue id names
     * @return the moves, in the order sent
     * @throws Refusal {@code MoveNotAllowed} for a body that is no such list, {@code InvalidName}
     *     for an issue id that is none
     */
    static StateMovesRequest stateMoves(final HttpServletRequest request, final String project) {
        final JsonNode body;
        try {
            body = RequestBodies.read(request);
        } catch (final WorkRefusal invalid) {
            throw BoardController.notAllowed(
                    "", "", "The body is not one JSON object of its size.");
        }
        final JsonNode list = body.get("moves");
        if (body.size() != 1
                || list == null
                || !list.isArray()
                || list.isEmpty()
                || list.size() > MOST_STATE_MOVES) {
            throw BoardController.notAllowed(
                    "", "", "The body must hold only moves, a list of 1 to 200.");
        }
        final List<StateMoveRequest> moves = new ArrayList<>();
        for (final JsonNode move : list) {
            moves.add(stateMove(move, project));
        }
        return new StateMovesRequest(moves);
    }

    private static StateMoveRequest stateMove(final JsonNode move, final String project) {
        if (!move.isObject()
                || !move.has("issue")
                || !move.has("to")
                || !Set.of("issue", "to", "reason", "through").containsAll(move.propertyNames())) {
            throw BoardController.notAllowed(
                    "",
                    "",
                    "Each move must hold an issue and a state, and at most a reason and the states"
                            + " it passes.");
        }
        final JsonNode issue = move.get("issue");
        final String id;
        try {
            id = Ids.issue(issue.isString() ? issue.asString() : "");
        } catch (final IllegalArgumentException invalid) {
            throw Refusal.invalidName("The issue id is invalid.", Map.of("project", project));
        }
        final JsonNode to = move.get("to");
        if (!to.isString() || !BoardController.STATE.matcher(to.asString()).matches()) {
            throw BoardController.notAllowed(id, "", "The destination must be a state's name.");
        }
        @Nullable String reason = null;
        if (move.has("reason")) {
            final JsonNode given = move.get("reason");
            if (!given.isString() || given.asString().length() > MOST_STATE_REASON) {
                throw BoardController.notAllowed(
                        id, "", "The reason must be a text of at most 2000 characters.");
            }
            reason = given.asString();
        }
        @Nullable List<String> through = null;
        if (move.has("through")) {
            final @Nullable List<String> passed = through(move.get("through"));
            if (passed == null) {
                throw BoardController.notAllowed(
                        id,
                        "",
                        "The states passed must be a list of at most "
                                + MOST_THROUGH
                                + " states' names.");
            }
            through = passed;
        }
        return new StateMoveRequest(id, to.asString(), reason, through);
    }

    /**
     * Reads a comment: at most {@link AccessFilter#MOST_TEXT_BODY} bytes, one JSON object with
     * exactly a text.
     *
     * @param request the request
     * @param issue the issue's checked id, which a refusal names
     * @return the comment
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no comment
     */
    static CommentRequest comment(final HttpServletRequest request, final String issue) {
        final JsonNode body =
                object(
                        request,
                        issue,
                        read -> RequestBodies.read(read, AccessFilter.MOST_TEXT_BODY));
        exactly(body, issue, Set.of("text"));
        final JsonNode text = body.get("text");
        if (!text.isString()) {
            throw Edits.refused(issue, "text", "The text must be a text.");
        }
        return new CommentRequest(text.asString());
    }

    /**
     * Reads a story's or an issue's title, named parts and own sections, and an issue's loose
     * paragraphs: at most {@link AccessFilter#MOST_TEXT_BODY} bytes, one JSON object with the
     * versions seen and any of a title and the kind's parts, each a text, null removing a part that
     * may be removed.
     *
     * @param request the request
     * @param id the item's checked id, which a refusal names
     * @param kind whether a story or an issue is changed
     * @return the change and the versions seen
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no change of that kind's text
     */
    static TextRequest text(
            final HttpServletRequest request, final String id, final TextEdit.Kind kind) {
        final JsonNode body =
                object(request, id, read -> RequestBodies.read(read, AccessFilter.MOST_TEXT_BODY));
        final Map<String, TextEdit.Part> parts =
                kind == TextEdit.Kind.STORY ? STORY_PARTS : ISSUE_PARTS;
        final Set<String> known = new java.util.HashSet<>(parts.keySet());
        known.add("title");
        known.add("seen");
        known.add("labels");
        known.add("sections");
        known.add("confirm");
        if (kind == TextEdit.Kind.ISSUE) {
            known.add("paragraphs");
        }
        members(body, id, known);
        final Basis seen = seen(body, id);
        final JsonNode confirm = body.get("confirm");
        if (confirm != null && !confirm.isBoolean()) {
            throw Edits.refused(id, "confirm", "The member confirm must be a boolean.");
        }
        @Nullable String title = null;
        if (body.has("title")) {
            final JsonNode value = body.get("title");
            if (!value.isString()) {
                throw Edits.refused(id, "title", "The title must be a text; it is never removed.");
            }
            title = value.asString();
        }
        final Map<TextEdit.Part, String> written = new EnumMap<>(TextEdit.Part.class);
        final Set<TextEdit.Part> removed = EnumSet.noneOf(TextEdit.Part.class);
        for (final Map.Entry<String, TextEdit.Part> part : parts.entrySet()) {
            final String name = part.getKey();
            if (!body.has(name)) {
                continue;
            }
            final JsonNode value = body.get(name);
            if (value.isNull()) {
                if (!part.getValue().removable()) {
                    throw Edits.refused(id, name, "The member " + name + " is never removed.");
                }
                removed.add(part.getValue());
            } else if (value.isString()) {
                written.put(part.getValue(), value.asString());
            } else {
                throw Edits.refused(
                        id,
                        name,
                        part.getValue().removable()
                                ? "The member " + name + " must be a text or null."
                                : "The member " + name + " must be a text; it is never removed.");
            }
        }
        return new TextRequest(
                new TextEdit(
                        kind,
                        title,
                        written,
                        removed,
                        labels(body, id),
                        sections(body, id),
                        paragraphs(body, id)),
                seen,
                confirm != null && confirm.asBoolean());
    }

    /** The most sections of the person's own headings one text edit names. */
    static final int MOST_SECTIONS = 50;

    /**
     * The sections of the person's own headings a text edit writes or removes, or none: a list of
     * at most {@link #MOST_SECTIONS} objects with a heading, a text or null and an optional rename,
     * each heading named once. A refusal never repeats what was sent.
     */
    private static List<TextEdit.Section> sections(final JsonNode body, final String id) {
        if (!body.has("sections")) {
            return List.of();
        }
        final JsonNode value = body.get("sections");
        if (!value.isArray() || value.size() > MOST_SECTIONS) {
            throw Edits.refused(
                    id,
                    "sections",
                    "The sections must be a list of at most " + MOST_SECTIONS + " sections.");
        }
        final List<TextEdit.Section> sections = new ArrayList<>();
        final Set<String> named = new java.util.HashSet<>();
        for (final JsonNode each : value) {
            if (!each.isObject()
                    || !each.has("heading")
                    || !each.has("text")
                    || !Set.of("heading", "text", "as").containsAll(each.propertyNames())) {
                throw Edits.refused(
                        id,
                        "sections",
                        "Each section must hold a heading and a text, and at most as.");
            }
            final JsonNode heading = each.get("heading");
            if (!heading.isString() || !TextEdit.Section.heading(heading.asString())) {
                throw Edits.refused(
                        id,
                        "sections",
                        "A heading must be one line of 1 to "
                                + TextEdit.MOST_HEADING
                                + " characters without control characters or #.");
            }
            final JsonNode text = each.get("text");
            if (!text.isNull() && !text.isString()) {
                throw Edits.refused(id, "sections", "A section's text must be a text or null.");
            }
            if (!named.add(heading.asString())) {
                throw Edits.refused(id, "sections", "A section is named twice.");
            }
            @Nullable String as = null;
            if (each.has("as")) {
                final JsonNode given = each.get("as");
                if (!given.isString()
                        || !TextEdit.Section.heading(given.asString())
                        || text.isNull()) {
                    throw Edits.refused(
                            id, "sections", "A rename needs a new heading and a non-null text.");
                }
                as = given.asString();
                if (!named.add(as)) {
                    throw Edits.refused(
                            id, "sections", "A section's rename conflicts with another heading.");
                }
            }
            sections.add(
                    new TextEdit.Section(
                            heading.asString(), text.isNull() ? null : text.asString(), as));
        }
        return List.copyOf(sections);
    }

    /** Reads exact loose paragraph targets and their replacements without repeating sent text. */
    private static List<TextEdit.Paragraph> paragraphs(final JsonNode body, final String id) {
        if (!body.has("paragraphs")) {
            return List.of();
        }
        final JsonNode value = body.get("paragraphs");
        if (!value.isArray()) {
            throw Edits.refused(id, "paragraphs", "The paragraphs must be a list.");
        }
        final List<TextEdit.Paragraph> paragraphs = new ArrayList<>();
        final Set<String> named = new java.util.HashSet<>();
        for (final JsonNode each : value) {
            if (!each.isObject() || each.size() != 2 || !each.has("text") || !each.has("now")) {
                throw Edits.refused(
                        id, "paragraphs", "Each paragraph must hold exactly text and now.");
            }
            final JsonNode text = each.get("text");
            final JsonNode now = each.get("now");
            if (!text.isString() || !now.isString() && !now.isNull()) {
                throw Edits.refused(
                        id,
                        "paragraphs",
                        "A paragraph needs its original text and a new text or null.");
            }
            if (!named.add(text.asString())) {
                throw Edits.refused(id, "paragraphs", "A loose paragraph is named twice.");
            }
            paragraphs.add(
                    new TextEdit.Paragraph(text.asString(), now.isNull() ? null : now.asString()));
        }
        return List.copyOf(paragraphs);
    }

    /**
     * The topic labels a text edit sets, or null when it names none: an array of texts, each a
     * topic label named once. A name outside them is refused as {@code LabelNotAllowed}, naming it
     * only when it is a well-formed label name.
     */
    private static @Nullable List<String> labels(final JsonNode body, final String id) {
        if (!body.has("labels")) {
            return null;
        }
        final JsonNode value = body.get("labels");
        if (!value.isArray()) {
            throw Edits.refused(id, "labels", "The labels must be a list of topic labels.");
        }
        final List<String> labels = new ArrayList<>();
        for (final JsonNode label : value) {
            if (!label.isString()) {
                throw Edits.refused(id, "labels", "Each label must be a text.");
            }
            final String name = label.asString();
            if (!TopicLabels.NAMES.contains(name)) {
                final Map<String, String> parameters = new java.util.LinkedHashMap<>();
                parameters.put("item", id);
                // The name is repeated only when it is one a tracker could hold.
                parameters.put("label", TopicLabels.wellFormed(name) ? name : "");
                throw new org.fuin.porelo.planner.core.Moves.Refused(
                        "LabelNotAllowed",
                        "The planner sets only its topic and platform labels.",
                        parameters);
            }
            if (labels.contains(name)) {
                throw Edits.refused(id, "labels", "A label is named twice.");
            }
            labels.add(name);
        }
        return TopicLabels.topic(labels);
    }

    private static Map<String, TextEdit.Part> parts(final TextEdit.Kind kind) {
        final Map<String, TextEdit.Part> parts = new java.util.LinkedHashMap<>();
        for (final TextEdit.Part part : TextEdit.Part.values()) {
            if (part.isOf(kind)) {
                parts.put(Edits.member(part), part);
            }
        }
        return java.util.Collections.unmodifiableMap(parts);
    }

    private static JsonNode object(
            final HttpServletRequest request,
            final String item,
            final java.util.function.Function<HttpServletRequest, JsonNode> reader) {
        try {
            return reader.apply(request);
        } catch (final WorkRefusal invalid) {
            throw Edits.refused(item, "", "The body is not one JSON object of its size.");
        }
    }

    private static void members(final JsonNode body, final String item, final Set<String> known) {
        for (final String name : body.propertyNames()) {
            if (!known.contains(name)) {
                // The unknown member's name is the caller's, so it is not repeated.
                throw Edits.refused(item, "", "The body holds a member it does not take.");
            }
        }
    }

    private static void exactly(final JsonNode body, final String item, final Set<String> all) {
        for (final String name : all) {
            if (!body.has(name)) {
                throw Edits.refused(item, name, "The body names no " + name + ".");
            }
        }
        members(body, item, all);
    }

    private static Basis seen(final JsonNode body, final String item) {
        final Basis seen = TrackerRequests.seen(body.get("seen"));
        if (seen == null) {
            throw Edits.refused(
                    item, "seen", "The body names no versions seen by item id, or more than 2000.");
        }
        return seen;
    }

    private static @Nullable String text(
            final JsonNode body,
            final String name,
            final String item,
            final Set<Fields.Field> named,
            final Fields.Field field) {
        if (!body.has(name)) {
            return null;
        }
        named.add(field);
        final JsonNode value = body.get(name);
        if (value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw Edits.refused(item, name, "The member " + name + " must be a text or null.");
        }
        return value.asString();
    }

    private static @Nullable Integer number(
            final JsonNode body,
            final String name,
            final String item,
            final Set<Fields.Field> named,
            final Fields.Field field) {
        if (!body.has(name)) {
            return null;
        }
        named.add(field);
        final JsonNode value = body.get(name);
        if (value.isNull()) {
            return null;
        }
        final OptionalInt number = WholeNumbers.intValue(value);
        if (number.isEmpty()) {
            throw Edits.refused(
                    item, name, "The member " + name + " must be a whole number or null.");
        }
        return number.getAsInt();
    }

    private static List<String> ids(
            final JsonNode body, final String name, final String item, final int most) {
        final JsonNode list = body.get(name);
        if (!list.isArray() || list.size() > most) {
            throw Edits.refused(
                    item,
                    name,
                    "The member " + name + " must be a list of at most " + most + " ids.");
        }
        final List<String> ids = new ArrayList<>();
        for (final JsonNode id : list) {
            try {
                ids.add(Ids.issue(id.isString() ? id.asString() : ""));
            } catch (final IllegalArgumentException invalid) {
                throw Edits.refused(item, name, "Each of " + name + " must be an issue's id.");
            }
        }
        return ids;
    }

    private static WorkRefusal noStory(final String fault) {
        return WorkRefusal.ideaRefused(NO_STORY, List.of(fault), null);
    }
}
