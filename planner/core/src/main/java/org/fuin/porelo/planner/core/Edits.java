package org.fuin.porelo.planner.core;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.jspecify.annotations.Nullable;

/**
 * Checks the edits a person keeps the board with by hand - an issue's fields, a story's issues, an
 * issue's blockers, a comment - against the board the caller read, before the store writes
 * anything; a text refusal repeats only a bounded offending line beside the board's own ids.
 */
public final class Edits {

    /** The refusal's name the window reads. */
    public static final String REFUSED = "EditNotAllowed";

    /** The refusal's name of an add of an issue the board does not offer. */
    public static final String NOT_UNLISTED = "NotUnlisted";

    /** How every comment the planner writes as its own record opens. */
    public static final String MARKER = "<!-- porelo:";

    /**
     * Anything that breaks one line: a C0 or C1 control character, NEL or a line or paragraph
     * separator.
     */
    private static final java.util.regex.Pattern BREAKS =
            java.util.regex.Pattern.compile("[\\x00-\\x1F\\x7F-\\x9F\\u2028\\u2029]");

    private Edits() {}

    /**
     * Checks only this write's targets against the versions the caller saw. Missing versions are
     * reported together before any changed item; extra basis entries do not affect the write.
     *
     * @param board the board the store holds
     * @param basis the versions the caller saw
     * @param targets the ids determined by {@link Targets}
     * @throws StoreException.BasisIncomplete for every target without a version
     * @throws StoreException.Changed for targets changed, absent or duplicated on the board
     */
    public static void unchanged(final Board board, final Basis basis, final Set<String> targets) {
        basis.unchanged(board, targets);
    }

    /**
     * Checks an add of an issue made outside the project: the board the store holds offers it among
     * the issues that are no items of the project.
     *
     * @param board the board the store holds
     * @param issue the issue's id
     * @return the issue as the board offers it
     * @throws Moves.Refused {@value #NOT_UNLISTED} for an issue the board does not offer, one on
     *     the board or outside its workflow among them
     */
    public static UnlistedIssue unlisted(final Board board, final String issue) {
        for (final UnlistedIssue offered : board.unlisted()) {
            if (offered.id().equals(issue)) {
                return offered;
            }
        }
        throw notUnlisted(issue);
    }

    /**
     * A refusal of an add of an issue the board does not offer, or no longer offers: the window
     * reads the board again.
     *
     * @param issue the issue's id
     * @return the refusal
     */
    public static Moves.Refused notUnlisted(final String issue) {
        return new Moves.Refused(
                NOT_UNLISTED,
                "The issue " + issue + " is not offered to add to the project.",
                Map.of("issue", issue));
    }

    /**
     * Checks a change of an issue's fields: the issue stands on the board the store holds.
     *
     * @param board the board the store holds
     * @param issue the issue's id
     * @param fields the fields to set
     * @throws Moves.Refused {@code NoSuchIssue} for an issue the board lacks, {@value #REFUSED} for
     *     a change that names no field or a priority the tracker lacks
     */
    public static void fields(final Board board, final String issue, final Fields fields) {
        known(board, issue);
        notHeld(board, issue);
        if (fields.none()) {
            throw refused(issue, "", "The body names no field to set.");
        }
        final String priority = fields.priority();
        if (fields.named().contains(Fields.Field.PRIORITY) && priority != null) {
            board.takes()
                    .lacks(priority)
                    .ifPresent(
                            why -> {
                                throw refused(issue, "priority", why);
                            });
        }
    }

    /**
     * Answers the stories an issue's new fields raise: an issue set above its story's priority
     * leaves the story below its open issues, so the same save raises it.
     *
     * @param board the board the store holds
     * @param issue the issue's id
     * @param fields the fields to set
     * @return each story to raise with the priority it is raised to
     * @throws Moves.Refused {@code MoveNotAllowed} when a story to raise cannot be set, such as one
     *     the board holds back, which refuses the issue's priority instead
     */
    public static Map<String, String> raisedByFields(
            final Board board, final String issue, final Fields fields) {
        final @Nullable String priority = fields.priority();
        if (!fields.named().contains(Fields.Field.PRIORITY) || priority == null) {
            return Map.of();
        }
        final boolean changes =
                board.issue(issue).map(held -> !priority.equals(held.priority())).orElse(false);
        return raised(
                board,
                StoryRules.leaving(board, Map.of(issue, priority), Map.of(), Map.of()),
                changes ? Set.of(issue) : Set.of());
    }

    /**
     * Answers the story a new issue list raises: an issue that joins a story of a lower priority
     * leaves it below its open issues, so the same save raises it.
     *
     * @param board the board the store holds
     * @param story the story's id
     * @param issues the story's new issue list
     * @return each story to raise with the priority it is raised to
     * @throws Moves.Refused {@code MoveNotAllowed} when the story to raise cannot be set
     */
    public static Map<String, String> raisedByStoryIssues(
            final Board board, final String story, final List<String> issues) {
        final List<String> held = board.story(story).map(Story::issues).orElse(List.of());
        final Set<String> joined = new HashSet<>(issues);
        joined.removeAll(held);
        return raised(
                board,
                StoryRules.leaving(board, Map.of(), Map.of(), Map.of(story, issues)),
                joined);
    }

    /**
     * Answers the story a new issue raises: an open issue made in a story of a lower priority, with
     * a priority above the story's, leaves it below that issue, so the same save raises it.
     *
     * @param board the board the store holds
     * @param story the story the issue is made in, or null for none
     * @param priority the issue's priority, or null for none
     * @param state the state the issue is made in, or null for the workflow's first
     * @return the story to raise with the priority it is raised to, the highest of its open issues
     *     with the new one among them, or none
     * @throws Moves.Refused {@code MoveNotAllowed} when the story to raise cannot be set
     */
    public static Map<String, String> raisedByNewIssue(
            final Board board,
            final @Nullable String story,
            final @Nullable String priority,
            final @Nullable String state) {
        if (story == null || priority == null) {
            return Map.of();
        }
        final String standing = state == null ? board.workflow().states().get(0) : state;
        if (!StoryRules.openBeforeReview(board, standing)) {
            return Map.of();
        }
        final Story held = board.story(story).orElse(null);
        if (held == null
                || StoryRules.rank(held.priority()).isEmpty()
                || StoryRules.rank(priority).isEmpty()
                || StoryRules.rank(held.priority()).getAsInt()
                        <= StoryRules.rank(priority).getAsInt()) {
            return Map.of();
        }
        // Raised to the highest priority of its open issues with the new one among them, so a story
        // already below another open issue is not left there by a save that touched it.
        String target = priority;
        final java.util.Optional<StoryRules.Floor> floor = StoryRules.highestOpen(board, story);
        if (floor.isPresent()
                && StoryRules.rank(floor.get().priority()).getAsInt()
                        < StoryRules.rank(target).getAsInt()) {
            target = floor.get().priority();
        }
        Priorities.check(board, story, target, false);
        return Map.of(story, target);
    }

    private static Map<String, String> raised(
            final Board board, final Board after, final Set<String> touched) {
        final Map<String, String> raised = StoryRules.raisedBy(board, after, touched);
        for (final Map.Entry<String, String> story : raised.entrySet()) {
            Priorities.check(board, story.getKey(), story.getValue(), false);
        }
        return raised;
    }

    /**
     * Checks a story's new issue list: every issue named once, on the board and no sub-issue of an
     * issue; an issue another story holds moves from it, since an issue belongs to one story. An
     * issue hung in or taken out, and a story one leaves, is held back by nothing.
     *
     * @param board the board the store holds
     * @param story the story's id
     * @param issues the issues' ids, in the story's order
     * @return whether the list differs from the story's, so anything is written
     * @throws Moves.Refused {@code NoSuchStory} or {@code NoSuchIssue} for an item the board lacks,
     *     {@value #REFUSED} for a list the board cannot hold
     */
    public static boolean storyIssues(
            final Board board, final String story, final List<String> issues) {
        final Story found = story(board, story);
        notHeld(board, story);
        if (!found.issuesWhole()) {
            // An issue the board left out would be dropped from a list written whole.
            throw refused(story, "issues", "The board does not show every issue of the story.");
        }
        final Takes.Most most = board.takes().mostChildren();
        if (issues.size() > most.most()) {
            throw refused(story, "issues", tooManyIssues(most));
        }
        final Map<String, String> holder = new HashMap<>();
        for (final Story other : board.stories()) {
            if (!other.id().equals(story)) {
                other.issues().forEach(id -> holder.putIfAbsent(id, other.id()));
            }
        }
        for (final String id : found.issues()) {
            if (!issues.contains(id)) {
                // Taken out, it would lose its story on the tracker, a write on an item held back.
                notHeld(board, id, story, "issues");
            }
        }
        final Set<String> named = new HashSet<>();
        for (final String id : issues) {
            final Issue issue = known(board, id);
            if (!named.add(id)) {
                throw refused(story, "issues", "The issue " + id + " is named twice.");
            }
            if (found.issues().contains(id)) {
                continue;
            }
            notHeld(board, id, story, "issues");
            final String other = holder.get(id);
            if (other != null) {
                // Hung in, it leaves the story that holds it in the same save, which that story's
                // own hold would refuse.
                notHeld(board, other, story, "issues");
            }
            if (issue.parent() != null) {
                throw refused(
                        story,
                        "issues",
                        "The issue " + id + " is a sub-issue of " + issue.parent() + ".");
            }
        }
        return !found.issues().equals(issues);
    }

    /**
     * Checks an issue's new blockers: each named once, on the board, not the issue itself, none
     * leading back to the issue through the blockers the board holds, and none added or taken out
     * held back.
     *
     * @param board the board the store holds
     * @param issue the issue's id
     * @param blockedBy the blockers' ids
     * @return whether the blockers differ from the issue's, so anything is written
     * @throws Moves.Refused {@code NoSuchIssue} for an issue the board lacks, {@value #REFUSED} for
     *     blockers the board cannot hold
     */
    public static boolean blockedBy(
            final Board board, final String issue, final List<String> blockedBy) {
        final Issue found = known(board, issue);
        notHeld(board, issue);
        blockersFit(board, issue, blockedBy.size(), found.waitsOn().size());
        final Set<String> named = new HashSet<>();
        for (final String id : blockedBy) {
            known(board, id);
            if (!named.add(id)) {
                throw refused(issue, "blockedBy", "The blocker " + id + " is named twice.");
            }
            if (id.equals(issue)) {
                throw refused(issue, "blockedBy", "An issue does not block itself.");
            }
            if (!found.blockedBy().contains(id)) {
                notHeld(board, id, issue, "blockedBy");
            }
        }
        for (final String id : found.blockedBy()) {
            if (!named.contains(id)) {
                notHeld(board, id, issue, "blockedBy");
            }
        }
        final Map<String, List<String>> waits = new LinkedHashMap<>();
        board.issues().forEach(each -> waits.put(each.id(), each.blockedBy()));
        waits.put(issue, List.copyOf(blockedBy));
        for (final String blocker : blockedBy) {
            if (reaches(waits, blocker, issue)) {
                throw refused(
                        issue,
                        "blockedBy",
                        "The blockers lead back to the issue through " + blocker + ".");
            }
        }
        return !Set.copyOf(found.blockedBy()).equals(named);
    }

    /**
     * Checks how many blockers an issue is to have, the same way for every save that sets them.
     *
     * @param board the board, which knows what its tracker takes
     * @param issue the issue's id, empty for a new one
     * @param blockers how many are named
     * @param outside how many issues outside the board it waits on, which the tracker counts too
     * @throws Moves.Refused {@value #REFUSED} for more than the tracker takes
     */
    static void blockersFit(
            final Board board, final String issue, final int blockers, final int outside) {
        final Takes.Most most = board.takes().mostBlockers();
        if (blockers + outside > most.most()) {
            throw refused(
                    issue,
                    "blockedBy",
                    "An issue has at most "
                            + most.most()
                            + " blockers"
                            + most.by()
                            + (outside == 0
                                    ? "."
                                    : ", the "
                                            + outside
                                            + " it waits on outside the board included."));
        }
    }

    /** The words of a refusal of more issues than a story may hold. */
    static String tooManyIssues(final Takes.Most most) {
        return "A story holds at most " + most.most() + " issues" + most.by() + ".";
    }

    /**
     * Checks a change of a story's or an issue's title and named parts: the item stands on the
     * board the store holds, the change names anything, the title is one line without control
     * characters, no part written is blank, and none of them, nor the labels it is left with, are
     * more than the tracker takes. A task at work on the issue does not refuse it: its result is
     * checked against the versions it read, as every write is.
     *
     * @param board the board the store holds
     * @param id the story's or the issue's id
     * @param edit the change
     * @return the change with its title without the spaces around it
     * @throws Moves.Refused {@code NoSuchStory} or {@code NoSuchIssue} for an item the board lacks,
     *     {@value #REFUSED} for a change that names nothing or a title or part out of bounds
     */
    public static TextEdit text(final Board board, final String id, final TextEdit edit) {
        final List<String> carried =
                edit.kind() == TextEdit.Kind.STORY
                        ? story(board, id).labels()
                        : known(board, id).labels();
        notHeld(board, id);
        final List<String> labels = edit.labels();
        if (labels != null) {
            labels(board.takes(), id, carried, labels);
        }
        return text(board.takes(), id, edit);
    }

    /**
     * Checks what of a change of an item's title and named parts needs no board: the change names
     * anything, the title is one line without control characters, no part written is blank, and
     * none is longer than the tracker takes.
     *
     * @param takes what the tracker takes
     * @param id the story's or the issue's id, empty for an issue not made yet
     * @param edit the change
     * @return the change with its title without the spaces around it
     * @throws Moves.Refused {@value #REFUSED} for a change that names nothing or a title or part
     *     out of bounds
     */
    public static TextEdit text(final Takes takes, final String id, final TextEdit edit) {
        final Takes.Most part = takes.mostText();
        if (edit.none()) {
            throw refused(id, "", "The body names no title and no part to write.");
        }
        String title = edit.title();
        if (title != null) {
            if (BREAKS.matcher(title).find()) {
                final String[] lines = title.split("\\R", -1);
                throw refused(
                        new TextEdit.Refused(
                                id,
                                "title",
                                TextEdit.Fault.BLANK_LINE,
                                lines.length > 1 ? lines[1] : title,
                                "The title must be one line without control characters."),
                        "title");
            }
            title = title.strip();
            final Takes.Most most = takes.mostTitle();
            if (title.isEmpty() || !most.holds(title)) {
                throw refused(
                        new TextEdit.Refused(
                                id,
                                "title",
                                TextEdit.Fault.LENGTH,
                                "",
                                "The title must have 1 to "
                                        + most.most()
                                        + " characters"
                                        + most.by()
                                        + "."),
                        "title");
            }
        }
        for (final Map.Entry<TextEdit.Part, String> written : edit.written().entrySet()) {
            final String text = written.getValue();
            if (text.isBlank() || !part.holds(text)) {
                throw refused(
                        new TextEdit.Refused(
                                id,
                                written.getKey().heading(),
                                text.isBlank() ? TextEdit.Fault.BLANK_LINE : TextEdit.Fault.LENGTH,
                                text,
                                "A part must have " + part.characters() + " and not be blank."),
                        member(written.getKey()));
            }
        }
        for (final TextEdit.Section section : edit.sections()) {
            final String text = section.text();
            if (text != null && (text.isBlank() || !part.holds(text))) {
                throw refused(
                        new TextEdit.Refused(
                                id,
                                section.heading(),
                                text.isBlank() ? TextEdit.Fault.BLANK_LINE : TextEdit.Fault.LENGTH,
                                text,
                                "A section must have " + part.characters() + " and not be blank."),
                        "sections");
            }
        }
        for (final TextEdit.Paragraph paragraph : edit.paragraphs()) {
            final String now = paragraph.now();
            final boolean blank = paragraph.text().isBlank() || now != null && now.isBlank();
            if (blank || !part.holds(paragraph.text()) || now != null && !part.holds(now)) {
                throw refused(
                        new TextEdit.Refused(
                                id,
                                "paragraphs",
                                blank ? TextEdit.Fault.BLANK_LINE : TextEdit.Fault.LENGTH,
                                "",
                                "A loose paragraph must have "
                                        + part.characters()
                                        + " and not be blank."),
                        "paragraphs");
            }
        }
        return new TextEdit(
                edit.kind(),
                title,
                edit.written(),
                edit.removed(),
                edit.labels(),
                edit.sections(),
                edit.paragraphs(),
                edit.attachment(),
                edit.answered());
    }

    /**
     * Checks the labels a save leaves an item with: those it carries that the planner never sets,
     * and the planner's own the save names.
     *
     * @param takes what the tracker takes
     * @param item the item's id, empty for one not made yet
     * @param carried the labels it carries
     * @param asked the planner's labels the save names
     * @throws Moves.Refused {@value #REFUSED} for more labels, or a longer one, than it takes
     */
    public static void labels(
            final Takes takes,
            final String item,
            final List<String> carried,
            final List<String> asked) {
        final Integer most = takes.labels();
        final String by = takes.tracker() == null ? "" : ", the most " + takes.tracker() + " takes";
        if (most != null && !asked.isEmpty() && TopicLabels.after(carried, asked).size() > most) {
            throw refused(item, "labels", "An item has at most " + most + " labels" + by + ".");
        }
        final Integer longest = takes.labelName();
        if (longest != null
                && asked.stream()
                        .anyMatch(name -> name.codePointCount(0, name.length()) > longest)) {
            throw refused(
                    item, "labels", "A label has at most " + longest + " characters" + by + ".");
        }
    }

    /**
     * The member of a text edit's body that names a part.
     *
     * @param part the part
     * @return the member's name
     */
    public static String member(final TextEdit.Part part) {
        return switch (part) {
            case COVERS -> "covers";
            case WHY_THIS_SIZE -> "whyThisSize";
            case WHAT_MUST_BE_TRUE -> "whatMustBeTrue";
            case PLAN -> "plan";
            case ACCEPTANCE -> "acceptance";
            case OPEN_QUESTIONS -> "openQuestions";
            case TO_BE_CHECKED -> "toBeChecked";
            case FINDINGS -> "findings";
            case GAIN -> "gain";
            case TEST -> "test";
        };
    }

    /**
     * Checks a comment: its issue stands on the board, and its text is not blank and no longer than
     * the tracker takes.
     *
     * @param board the board the store holds
     * @param issue the issue's id
     * @param text the comment's text
     * @throws Moves.Refused {@code NoSuchIssue} for an issue the board lacks, {@value #REFUSED} for
     *     a text out of bounds
     */
    public static void comment(final Board board, final String issue, final String text) {
        known(board, issue);
        final Takes.Most most = board.takes().mostComment();
        if (text.isBlank() || !most.holds(text)) {
            throw refused(
                    issue,
                    "text",
                    "The comment must have " + most.characters() + " and not be blank.");
        }
        if (text.strip().startsWith(MARKER)) {
            // The planner reads its own records from comments that open with its marker.
            throw refused(issue, "text", "A comment does not open with the planner's own marker.");
        }
    }

    /**
     * A refusal of an edit.
     *
     * @param item the story's or the issue's id the edit is about, or empty
     * @param field the member of the body it is about, or empty
     * @param reason why, in fixed words
     * @return the refusal
     */
    public static Moves.Refused refused(
            final String item, final String field, final String reason) {
        final Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("item", item);
        parameters.put("field", field);
        parameters.put("reason", reason);
        return new Moves.Refused(REFUSED, reason, parameters);
    }

    /**
     * Carries a refused text's repair location into the edit refusal the app answers.
     *
     * @param refused the store's or text check's refusal
     * @param field the request member, or empty when the store names only a heading
     * @return the edit refusal with its part, fault and bounded offending line
     */
    public static Moves.Refused refused(final TextEdit.Refused refused, final String field) {
        final String reason = String.valueOf(refused.getMessage());
        final Map<String, String> parameters =
                new LinkedHashMap<>(refused(refused.item(), field, reason).parameters());
        parameters.put("part", refused.part());
        parameters.put("fault", refused.fault().name());
        parameters.put("found", refused.found());
        return new Moves.Refused(REFUSED, reason, parameters);
    }

    /**
     * Refuses an edit of an item held back by its warnings or an id it shares, so a hand edit
     * cannot be built on by the planner's own writes; an issue its tracker has closed under an open
     * state may still be edited.
     */
    private static void notHeld(final Board board, final String id) {
        final Optional<String> held = board.holdsEdit(id);
        if (held.isPresent()) {
            throw refused(id, "", held.get());
        }
    }

    /**
     * Refuses an edit of another item's list that adds or takes out an item held back, which a
     * write would link or unlink on the tracker; one kept in the list is neither.
     */
    private static void notHeld(
            final Board board, final String id, final String edited, final String field) {
        final Optional<String> held = board.holdsEdit(id);
        if (held.isPresent()) {
            throw refused(edited, field, held.get());
        }
    }

    private static Story story(final Board board, final String id) {
        twice(board, id);
        return board.story(id)
                .orElseThrow(
                        () ->
                                new Moves.Refused(
                                        "NoSuchStory",
                                        "There is no story " + id + ".",
                                        Map.of("story", id)));
    }

    /** Refuses an id that names two items, which no edit can tell apart. */
    private static void twice(final Board board, final String id) {
        final Optional<String> twice = board.twice(id);
        if (twice.isPresent()) {
            throw refused(id, "", twice.get());
        }
    }

    private static Issue known(final Board board, final String id) {
        twice(board, id);
        return board.issue(id)
                .orElseThrow(
                        () ->
                                new Moves.Refused(
                                        "NoSuchIssue",
                                        "There is no issue " + id + ".",
                                        Map.of("issue", id)));
    }

    /** Whether one issue waits on another through the blockers, however deep. */
    static boolean reaches(
            final Map<String, List<String>> waits, final String from, final String to) {
        final Set<String> seen = new HashSet<>();
        final Deque<String> open = new ArrayDeque<>(List.of(from));
        while (!open.isEmpty()) {
            final String at = open.pop();
            if (at.equals(to)) {
                return true;
            }
            if (seen.add(at)) {
                open.addAll(waits.getOrDefault(at, List.of()));
            }
        }
        return false;
    }
}
