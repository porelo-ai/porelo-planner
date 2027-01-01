package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.contracts.base.DraftReading;
import org.fuin.porelo.contracts.base.Given;
import org.fuin.porelo.contracts.planner.Idea;
import org.fuin.porelo.contracts.planner.IdeaIssue;
import org.fuin.porelo.contracts.planner.IssueFieldsRequest;
import org.fuin.porelo.contracts.planner.IssueTextRequest;
import org.fuin.porelo.contracts.planner.ListIssueRequest;
import org.fuin.porelo.contracts.planner.OwnSectionEdit;
import org.fuin.porelo.contracts.planner.ParagraphEdit;
import org.fuin.porelo.contracts.planner.Priority;
import org.fuin.porelo.contracts.planner.StateMove;
import org.fuin.porelo.contracts.planner.StateMoves;
import org.fuin.porelo.contracts.planner.StoryTextRequest;
import org.fuin.porelo.contracts.planner.TopicLabel;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TopicLabels;
import org.jspecify.annotations.Nullable;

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
    record StoryRequest(NewIdeas.Idea idea, Basis seen, @Nullable Boolean confirm) {}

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
            @Nullable Boolean confirm) {}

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
            String issue, String to, @Nullable String reason, @Nullable List<String> through) {}

    /** The most states a move passes on its way to its target. */
    static final int MOST_THROUGH = 20;

    /** The most ids a list of issues or blockers names, the planner's own bound. */
    static final int MOST_LISTED = Takes.LIST;

    /**
     * Reads the states a move passes before its target: a list of at most {@link #MOST_THROUGH}
     * states' names.
     *
     * @param states the member as read
     * @return the states in order, or null when the member is no such list
     */
    static @Nullable List<String> through(final @Nullable List<@Nullable String> states) {
        if (states == null || states.size() > MOST_THROUGH) {
            return null;
        }
        final List<String> through = new ArrayList<>();
        for (final @Nullable String state : states) {
            if (state == null || !BoardController.STATE.matcher(state).matches()) {
                return null;
            }
            through.add(state);
        }
        return List.copyOf(through);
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
     * @param issue the issue's checked id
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

    /**
     * Reads a new story: at most {@link AccessFilter#MOST_BODY} bytes with exactly an idea object
     * and the versions seen, or with exactly a story, a list of existing issues' ids and the
     * versions seen.
     *
     * @param request the request
     * @param fromIssuesOffered refuses a body naming existing issues when the store makes no story
     *     from them, before anything else of the body is checked
     * @return the story and the faults of its shape
     * @throws WorkRefusal {@code IdeaRefused} for a body that is no new story
     */
    static StoryBody story(final HttpServletRequest request, final Runnable fromIssuesOffered) {
        final SentBody body;
        try {
            body = SentBody.of(request, AccessFilter.MOST_BODY);
        } catch (final WorkRefusal invalid) {
            throw noStory("body: " + NO_STORY);
        }
        if (body.names("existing")) {
            // A store that makes no story from issues refuses the call before its body is judged.
            fromIssuesOffered.run();
            return fromIssues(
                    body.as(org.fuin.porelo.contracts.planner.StoryFromIssuesRequest::readDraft));
        }
        return newStory(body.as(org.fuin.porelo.contracts.planner.StoryRequest::readDraft));
    }

    private static NewStory newStory(
            final SentBody.Draft<org.fuin.porelo.contracts.planner.StoryRequest.Draft> body) {
        final boolean confirm = storyConfirmed(body, body.read().confirm());
        exactlyOneForm(body, "idea");
        final Basis seen = TrackerRequests.seen(body.read().seen());
        if (seen == null) {
            throw noStory(SEEN);
        }
        final Idea.Draft idea = body.read().idea();
        if (idea == null) {
            throw noStory("idea: The idea must be an object with a story and issues.");
        }
        final Map<String, String> places = new java.util.LinkedHashMap<>();
        places.put("idea", "idea");
        places.put("idea.story", "story");
        final List<IdeaIssue.@Nullable Draft> issues = idea.issues();
        for (int index = 0; issues != null && index < issues.size(); index++) {
            places.put("idea.issues[" + index + "]", "issues[" + index + "]");
        }
        final List<String> shape = new ArrayList<>(TrackerRequests.shape(body.unknown(), places));
        if (issues == null) {
            // Read as none, a mistyped list would make the story without the issues sent with it.
            shape.add("issues: The issues must be a list, empty for a story without issues.");
        }
        return new NewStory(
                new StoryRequest(
                        TrackerRequests.idea(body, idea), seen, confirm ? Boolean.TRUE : null),
                shape);
    }

    /** Whether a new story's body confirms the lines that name who asked for them. */
    private static boolean storyConfirmed(
            final SentBody.Draft<?> body, final @Nullable Boolean confirm) {
        if (body.holds("confirm") && confirm == null) {
            throw noStory("confirm: The member confirm must be a boolean.");
        }
        return Boolean.TRUE.equals(confirm);
    }

    /** Refuses a new story's body that holds other members than one of its two forms. */
    private static void exactlyOneForm(final SentBody.Draft<?> body, final String member) {
        if (body.missing(member) || body.missing("seen") || body.unknown("")) {
            throw noStory(
                    "body: The body must hold exactly an idea and seen, or exactly a story,"
                            + " the existing issues and seen.");
        }
    }

    /** Reads a new story over issues that stand. */
    private static FromIssues fromIssues(
            final SentBody.Draft<org.fuin.porelo.contracts.planner.StoryFromIssuesRequest.Draft>
                    body) {
        final boolean confirm = storyConfirmed(body, body.read().confirm());
        exactlyOneForm(body, "story");
        final Basis seen = TrackerRequests.seen(body.read().seen());
        if (seen == null) {
            throw noStory(SEEN);
        }
        final List<@Nullable String> list = body.read().existing();
        if (list == null || list.isEmpty() || list.size() > MOST_LISTED) {
            throw noStory(
                    "existing: The existing issues must be a list of 1 to "
                            + MOST_LISTED
                            + " issues' ids.");
        }
        final List<String> existing = new ArrayList<>();
        for (final @Nullable String id : list) {
            try {
                existing.add(Ids.issue(id == null ? "" : id));
            } catch (final IllegalArgumentException invalid) {
                // What was sent is repeated only once it is known to be an issue's id.
                throw noStory("existing[" + existing.size() + "]: The id must be an issue's id.");
            }
        }
        return new FromIssues(
                new StoryFromIssuesRequest(
                        TrackerRequests.story(body.read().story()),
                        existing,
                        seen,
                        confirm ? Boolean.TRUE : null),
                TrackerRequests.shape(body.unknown(), Map.of("story", "story")));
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
        final SentBody.Draft<IssueFieldsRequest.Draft> body =
                body(request, SentBody.MOST, issue, IssueFieldsRequest::readDraft);
        known(body, issue);
        final IssueFieldsRequest.Draft read = body.read();
        final Basis seen = seen(read.seen(), issue);
        final Set<Fields.Field> named = EnumSet.noneOf(Fields.Field.class);
        final Priority asked = read.priority();
        final String size = text(body, "size", value(read.size()), issue, named, Fields.Field.SIZE);
        final Integer estimate =
                number(
                        body,
                        "estimateMinutes",
                        value(read.estimateMinutes()),
                        issue,
                        named,
                        Fields.Field.ESTIMATE);
        final String priority =
                text(
                        body,
                        "priority",
                        asked == null ? null : asked.text(),
                        issue,
                        named,
                        Fields.Field.PRIORITY);
        final Integer rank =
                number(body, "rank", value(read.rank()), issue, named, Fields.Field.RANK);
        try {
            return new FieldsEdit(new Fields(named, size, estimate, priority, rank), seen);
        } catch (final IllegalArgumentException outOfBounds) {
            // Fields' words are fixed and never repeat a value.
            throw Edits.refused(issue, "", String.valueOf(outOfBounds.getMessage()));
        }
    }

    /**
     * Reads a story's whole issue list: at most {@link AccessFilter#MOST_BODY} bytes, one JSON
     * object with exactly a list of issue ids and the versions seen.
     *
     * @param request the request
     * @param story the story's checked id, which a refusal names
     * @return the list and the versions seen
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no issue list
     */
    static StoryIssuesRequest storyIssues(final HttpServletRequest request, final String story) {
        final SentBody.Draft<org.fuin.porelo.contracts.planner.StoryIssuesRequest.Draft> body =
                body(
                        request,
                        AccessFilter.MOST_BODY,
                        story,
                        org.fuin.porelo.contracts.planner.StoryIssuesRequest::readDraft);
        known(body, story);
        exactly(body, story, "issues", "seen");
        return new StoryIssuesRequest(
                ids(body.read().issues(), "issues", story, MOST_LISTED),
                seen(body.read().seen(), story));
    }

    /**
     * Reads an add of an issue made outside the project: at most 65536 bytes, one JSON object with
     * exactly an issue's id and the versions seen; whether the board offers that issue is judged
     * where the board is known.
     *
     * @param request the request
     * @return the issue and the versions seen
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no such add
     */
    static ListRequest listed(final HttpServletRequest request) {
        final SentBody.Draft<ListIssueRequest.Draft> body =
                body(request, SentBody.MOST, "", ListIssueRequest::readDraft);
        exactly(body, "", "issue", "seen");
        final String issue = body.read().issue();
        if (issue == null || !Ids.isIssue(issue)) {
            throw Edits.refused("", "issue", "The issue must be an issue's id.");
        }
        return new ListRequest(issue, seen(body.read().seen(), ""));
    }

    /**
     * Reads an issue's whole list of blockers: at most {@link AccessFilter#MOST_BODY} bytes, one
     * JSON object with exactly a list of issue ids and the versions seen.
     *
     * @param request the request
     * @param issue the issue's checked id, which a refusal names
     * @return the list and the versions seen
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no list of blockers
     */
    static BlockedByRequest blockedBy(final HttpServletRequest request, final String issue) {
        final SentBody.Draft<org.fuin.porelo.contracts.planner.BlockedByRequest.Draft> body =
                body(
                        request,
                        AccessFilter.MOST_BODY,
                        issue,
                        org.fuin.porelo.contracts.planner.BlockedByRequest::readDraft);
        known(body, issue);
        exactly(body, issue, "blockedBy", "seen");
        return new BlockedByRequest(
                ids(body.read().blockedBy(), "blockedBy", issue, MOST_LISTED),
                seen(body.read().seen(), issue));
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
        final SentBody.Draft<StateMoves.Draft> body;
        try {
            body = SentBody.of(request, SentBody.MOST).as(StateMoves::readDraft);
        } catch (final WorkRefusal invalid) {
            throw BoardController.notAllowed(
                    "", "", "The body is not one JSON object of its size.");
        }
        final List<StateMove.@Nullable Draft> list = body.read().moves();
        if (body.unknown("") || list == null || list.isEmpty() || list.size() > MOST_STATE_MOVES) {
            throw BoardController.notAllowed(
                    "", "", "The body must hold only moves, a list of 1 to 200.");
        }
        final List<StateMoveRequest> moves = new ArrayList<>();
        for (final StateMove.@Nullable Draft move : list) {
            moves.add(stateMove(body, "moves[" + moves.size() + "]", move, project));
        }
        return new StateMovesRequest(moves);
    }

    private static StateMoveRequest stateMove(
            final SentBody.Draft<StateMoves.Draft> body,
            final String at,
            final StateMove.@Nullable Draft move,
            final String project) {
        if (move == null
                || body.missing(at + ".issue")
                || body.missing(at + ".to")
                || body.unknown(at)) {
            throw BoardController.notAllowed(
                    "",
                    "",
                    "Each move must hold an issue and a state, and at most a reason and the states"
                            + " it passes.");
        }
        final String issue = move.issue();
        final String id;
        try {
            id = Ids.issue(issue == null ? "" : issue);
        } catch (final IllegalArgumentException invalid) {
            throw Refusal.invalidName("The issue id is invalid.", Map.of("project", project));
        }
        final String to = move.to();
        if (to == null || !BoardController.STATE.matcher(to).matches()) {
            throw BoardController.notAllowed(id, "", "The destination must be a state's name.");
        }
        final String reason = move.reason();
        if (body.holds(at + ".reason") && (reason == null || reason.length() > MOST_STATE_REASON)) {
            throw BoardController.notAllowed(
                    id, "", "The reason must be a text of at most 2000 characters.");
        }
        @Nullable List<String> through = null;
        if (body.holds(at + ".through")) {
            through = through(move.through());
            if (through == null) {
                throw BoardController.notAllowed(
                        id,
                        "",
                        "The states passed must be a list of at most "
                                + MOST_THROUGH
                                + " states' names.");
            }
        }
        return new StateMoveRequest(id, to, reason, through);
    }

    /**
     * Reads a comment: at most {@link AccessFilter#MOST_BODY} bytes, one JSON object with exactly a
     * text.
     *
     * @param request the request
     * @param issue the issue's checked id, which a refusal names
     * @return the comment
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no comment
     */
    static CommentRequest comment(final HttpServletRequest request, final String issue) {
        final SentBody.Draft<org.fuin.porelo.contracts.planner.CommentRequest.Draft> body =
                body(
                        request,
                        AccessFilter.MOST_BODY,
                        issue,
                        org.fuin.porelo.contracts.planner.CommentRequest::readDraft);
        exactly(body, issue, "text");
        final String text = body.read().text();
        if (text == null) {
            throw Edits.refused(issue, "text", "The text must be a text.");
        }
        return new CommentRequest(text);
    }

    /**
     * Reads a story's or an issue's title, named parts and own sections, and an issue's loose
     * paragraphs: at most {@link AccessFilter#MOST_BODY} bytes, one JSON object with the versions
     * seen and any of a title and the kind's parts, each a text, null removing a part that may be
     * removed.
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
        return kind == TextEdit.Kind.STORY ? storyText(request, id) : issueText(request, id);
    }

    private static TextRequest storyText(final HttpServletRequest request, final String id) {
        final SentBody.Draft<StoryTextRequest.Draft> body =
                body(request, AccessFilter.MOST_BODY, id, StoryTextRequest::readDraft);
        final StoryTextRequest.Draft read = body.read();
        known(body, id);
        final Basis seen = seen(read.seen(), id);
        final boolean confirm = confirmed(body, read.confirm(), id);
        final String title = title(body, read.title(), id);
        final Map<TextEdit.Part, String> written = new EnumMap<>(TextEdit.Part.class);
        final Set<TextEdit.Part> removed = EnumSet.noneOf(TextEdit.Part.class);
        STORY_PARTS.forEach(
                (name, part) ->
                        part(body, id, name, part, storyPart(read, part), written, removed));
        return new TextRequest(
                new TextEdit(
                        TextEdit.Kind.STORY,
                        title,
                        written,
                        removed,
                        labels(body, read.labels(), id),
                        sections(body, read.sections(), id),
                        List.of()),
                seen,
                confirm);
    }

    private static TextRequest issueText(final HttpServletRequest request, final String id) {
        final SentBody.Draft<IssueTextRequest.Draft> body =
                body(request, AccessFilter.MOST_BODY, id, IssueTextRequest::readDraft);
        final IssueTextRequest.Draft read = body.read();
        known(body, id);
        final Basis seen = seen(read.seen(), id);
        final boolean confirm = confirmed(body, read.confirm(), id);
        final String title = title(body, read.title(), id);
        final Map<TextEdit.Part, String> written = new EnumMap<>(TextEdit.Part.class);
        final Set<TextEdit.Part> removed = EnumSet.noneOf(TextEdit.Part.class);
        ISSUE_PARTS.forEach(
                (name, part) ->
                        part(body, id, name, part, issuePart(read, part), written, removed));
        return new TextRequest(
                new TextEdit(
                        TextEdit.Kind.ISSUE,
                        title,
                        written,
                        removed,
                        labels(body, read.labels(), id),
                        sections(body, read.sections(), id),
                        paragraphs(body, read.paragraphs(), id)),
                seen,
                confirm);
    }

    private static @Nullable String storyPart(
            final StoryTextRequest.Draft read, final TextEdit.Part part) {
        return switch (part) {
            case COVERS -> read.covers();
            case WHAT_MUST_BE_TRUE -> read.whatMustBeTrue();
            case PLAN -> value(read.plan());
            case ACCEPTANCE -> value(read.acceptance());
            case OPEN_QUESTIONS -> value(read.openQuestions());
            case TO_BE_CHECKED -> value(read.toBeChecked());
            case GAIN -> value(read.gain());
            case TEST -> value(read.test());
            case WHY_THIS_SIZE, FINDINGS -> null;
        };
    }

    private static @Nullable String issuePart(
            final IssueTextRequest.Draft read, final TextEdit.Part part) {
        return switch (part) {
            case COVERS -> read.covers();
            case WHY_THIS_SIZE -> value(read.whyThisSize());
            case WHAT_MUST_BE_TRUE -> read.whatMustBeTrue();
            case PLAN -> value(read.plan());
            case ACCEPTANCE -> value(read.acceptance());
            case OPEN_QUESTIONS -> value(read.openQuestions());
            case TO_BE_CHECKED -> value(read.toBeChecked());
            case FINDINGS -> value(read.findings());
            case GAIN, TEST -> null;
        };
    }

    /** Takes one part of a text edit: left out it stays, null removes it where it may go. */
    private static void part(
            final SentBody.Draft<?> body,
            final String id,
            final String name,
            final TextEdit.Part part,
            final @Nullable String text,
            final Map<TextEdit.Part, String> written,
            final Set<TextEdit.Part> removed) {
        if (text != null) {
            written.put(part, text);
        } else if (body.isNull(name)) {
            if (!part.removable()) {
                throw Edits.refused(id, name, "The member " + name + " is never removed.");
            }
            removed.add(part);
        } else if (body.wrong(name)) {
            throw Edits.refused(
                    id,
                    name,
                    part.removable()
                            ? "The member " + name + " must be a text or null."
                            : "The member " + name + " must be a text; it is never removed.");
        }
    }

    private static boolean confirmed(
            final SentBody.Draft<?> body, final @Nullable Boolean confirm, final String id) {
        if (body.holds("confirm") && confirm == null) {
            throw Edits.refused(id, "confirm", "The member confirm must be a boolean.");
        }
        return Boolean.TRUE.equals(confirm);
    }

    private static @Nullable String title(
            final SentBody.Draft<?> body, final @Nullable String title, final String id) {
        if (body.holds("title") && title == null) {
            throw Edits.refused(id, "title", "The title must be a text; it is never removed.");
        }
        return title;
    }

    /** The most sections of the person's own headings one text edit names. */
    static final int MOST_SECTIONS = 50;

    /**
     * The sections of the person's own headings a text edit writes or removes, or none: a list of
     * at most {@link #MOST_SECTIONS} objects with a heading, a text or null and an optional rename,
     * each heading named once. A refusal never repeats what was sent.
     */
    private static List<TextEdit.Section> sections(
            final SentBody.Draft<?> body,
            final @Nullable List<OwnSectionEdit.@Nullable Draft> sent,
            final String id) {
        if (!body.holds("sections")) {
            return List.of();
        }
        if (sent == null || sent.size() > MOST_SECTIONS) {
            throw Edits.refused(
                    id,
                    "sections",
                    "The sections must be a list of at most " + MOST_SECTIONS + " sections.");
        }
        final List<TextEdit.Section> sections = new ArrayList<>();
        final Set<String> named = new java.util.HashSet<>();
        for (final OwnSectionEdit.@Nullable Draft each : sent) {
            final String at = "sections[" + sections.size() + "]";
            if (each == null
                    || body.missing(at + ".heading")
                    || body.missing(at + ".text")
                    || body.unknown(at)) {
                throw Edits.refused(
                        id,
                        "sections",
                        "Each section must hold a heading and a text, and at most as.");
            }
            final String heading = each.heading();
            if (heading == null || !TextEdit.Section.heading(heading)) {
                throw Edits.refused(
                        id,
                        "sections",
                        "A heading must be one line of 1 to "
                                + TextEdit.MOST_HEADING
                                + " characters without control characters or #.");
            }
            final String text = each.text();
            if (body.wrong(at + ".text")) {
                throw Edits.refused(id, "sections", "A section's text must be a text or null.");
            }
            if (!named.add(heading)) {
                throw Edits.refused(id, "sections", "A section is named twice.");
            }
            final String as = each.as();
            if (body.holds(at + ".as")) {
                if (as == null || !TextEdit.Section.heading(as) || text == null) {
                    throw Edits.refused(
                            id, "sections", "A rename needs a new heading and a non-null text.");
                }
                if (!named.add(as)) {
                    throw Edits.refused(
                            id, "sections", "A section's rename conflicts with another heading.");
                }
            }
            sections.add(new TextEdit.Section(heading, text, as));
        }
        return List.copyOf(sections);
    }

    /** Reads exact loose paragraph targets and their replacements without repeating sent text. */
    private static List<TextEdit.Paragraph> paragraphs(
            final SentBody.Draft<?> body,
            final @Nullable List<ParagraphEdit.@Nullable Draft> sent,
            final String id) {
        if (!body.holds("paragraphs")) {
            return List.of();
        }
        if (sent == null) {
            throw Edits.refused(id, "paragraphs", "The paragraphs must be a list.");
        }
        final List<TextEdit.Paragraph> paragraphs = new ArrayList<>();
        final Set<String> named = new java.util.HashSet<>();
        for (final ParagraphEdit.@Nullable Draft each : sent) {
            final String at = "paragraphs[" + paragraphs.size() + "]";
            if (each == null
                    || body.missing(at + ".text")
                    || body.missing(at + ".now")
                    || body.unknown(at)) {
                throw Edits.refused(
                        id, "paragraphs", "Each paragraph must hold exactly text and now.");
            }
            final String text = each.text();
            if (text == null || body.wrong(at + ".now")) {
                throw Edits.refused(
                        id,
                        "paragraphs",
                        "A paragraph needs its original text and a new text or null.");
            }
            if (!named.add(text)) {
                throw Edits.refused(id, "paragraphs", "A loose paragraph is named twice.");
            }
            paragraphs.add(new TextEdit.Paragraph(text, each.now()));
        }
        return List.copyOf(paragraphs);
    }

    /**
     * The topic labels a text edit sets, or null when it names none: an array of texts, each a
     * topic label named once. A name outside them is refused as {@code LabelNotAllowed}, naming it
     * only when it is a well-formed label name.
     */
    private static @Nullable List<String> labels(
            final SentBody.Draft<?> body,
            final @Nullable List<@Nullable TopicLabel> sent,
            final String id) {
        if (!body.holds("labels")) {
            return null;
        }
        if (sent == null) {
            throw Edits.refused(id, "labels", "The labels must be a list of topic labels.");
        }
        final List<String> labels = new ArrayList<>();
        for (final @Nullable TopicLabel label : sent) {
            if (label == null) {
                if (!(body.sent("labels[" + labels.size() + "]") instanceof final String name)) {
                    throw Edits.refused(id, "labels", "Each label must be a text.");
                }
                final Map<String, String> parameters = new java.util.LinkedHashMap<>();
                parameters.put("item", id);
                // The name is repeated only when it is one a tracker could hold.
                parameters.put("label", TopicLabels.wellFormed(name) ? name : "");
                throw new org.fuin.porelo.planner.core.Moves.Refused(
                        "LabelNotAllowed",
                        "The planner sets only its topic and platform labels.",
                        parameters);
            }
            if (labels.contains(label.text())) {
                throw Edits.refused(id, "labels", "A label is named twice.");
            }
            labels.add(label.text());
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

    private static <D> SentBody.Draft<D> body(
            final HttpServletRequest request,
            final int most,
            final String item,
            final Function<@Nullable Object, DraftReading<D>> reading) {
        try {
            return SentBody.of(request, most).as(reading);
        } catch (final WorkRefusal invalid) {
            throw Edits.refused(item, "", "The body is not one JSON object of its size.");
        }
    }

    private static void known(final SentBody.Draft<?> body, final String item) {
        if (body.unknown("")) {
            // The unknown member's name is the caller's, so it is not repeated.
            throw Edits.refused(item, "", "The body holds a member it does not take.");
        }
    }

    private static void exactly(
            final SentBody.Draft<?> body, final String item, final String... all) {
        for (final String name : all) {
            if (body.missing(name)) {
                throw Edits.refused(item, name, "The body names no " + name + ".");
            }
        }
        known(body, item);
    }

    private static Basis seen(
            final @Nullable Map<String, @Nullable String> sent, final String item) {
        final Basis seen = TrackerRequests.seen(sent);
        if (seen == null) {
            throw Edits.refused(
                    item, "seen", "The body names no versions seen by item id, or more than 2000.");
        }
        return seen;
    }

    /** What a member that null clears was given, or null when it was left out or cleared. */
    static <T> @Nullable T value(final @Nullable Given<T> given) {
        return given == null ? null : given.value();
    }

    private static @Nullable String text(
            final SentBody.Draft<?> body,
            final String name,
            final @Nullable String read,
            final String item,
            final Set<Fields.Field> named,
            final Fields.Field field) {
        if (!body.holds(name)) {
            return null;
        }
        named.add(field);
        if (body.noSuchWord(name)) {
            // No field takes an empty text, so its own words refuse it.
            return "";
        }
        if (body.wrong(name)) {
            throw Edits.refused(item, name, "The member " + name + " must be a text or null.");
        }
        return read;
    }

    private static @Nullable Integer number(
            final SentBody.Draft<?> body,
            final String name,
            final @Nullable Long read,
            final String item,
            final Set<Fields.Field> named,
            final Fields.Field field) {
        if (!body.holds(name)) {
            return null;
        }
        named.add(field);
        if (body.wrong(name) || read != null && read.intValue() != read) {
            throw Edits.refused(
                    item, name, "The member " + name + " must be a whole number or null.");
        }
        return read == null ? null : read.intValue();
    }

    private static List<String> ids(
            final @Nullable List<@Nullable String> list,
            final String name,
            final String item,
            final int most) {
        if (list == null || list.size() > most) {
            throw Edits.refused(
                    item,
                    name,
                    "The member " + name + " must be a list of at most " + most + " ids.");
        }
        final List<String> ids = new ArrayList<>();
        for (final @Nullable String id : list) {
            try {
                ids.add(Ids.issue(id == null ? "" : id));
            } catch (final IllegalArgumentException invalid) {
                throw Edits.refused(item, name, "Each of " + name + " must be an issue's id.");
            }
        }
        return ids;
    }

    private static WorkRefusal noStory(final String fault) {
        return WorkRefusal.ideaRefused(NO_STORY, List.of(fault));
    }
}
