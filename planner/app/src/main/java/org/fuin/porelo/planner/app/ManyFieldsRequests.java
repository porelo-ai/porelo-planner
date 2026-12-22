package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.contracts.planner.IssueFieldsSet;
import org.fuin.porelo.contracts.planner.ManyFields;
import org.fuin.porelo.contracts.planner.Priority;
import org.fuin.porelo.contracts.planner.StoryPrioritySet;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.FieldsOfMany;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * Reads the body of a call that sets the fields of many issues and the priorities of many stories,
 * as the contract describes it, into the asks the core judges. A refusal never repeats what was
 * sent.
 */
final class ManyFieldsRequests {

    /** The most issues one body holds. */
    static final int MOST_ISSUES = 200;

    /** The most stories one body holds. */
    static final int MOST_STORIES = 100;

    private ManyFieldsRequests() {}

    /**
     * The asks of one body, as the core judges them.
     *
     * @param issues the issues, in the order sent
     * @param stories the stories, in the order sent
     */
    record Asks(List<FieldsOfMany.IssueAsk> issues, List<FieldsOfMany.StoryAsk> stories) {}

    /**
     * Reads the body: at most 65536 bytes, one JSON object with at most 200 issues and 100 stories,
     * at least one item among them; an issue holds its id and at least one of a priority, a size
     * (or null) and a story; a story holds exactly its id and a priority.
     *
     * @param request the request
     * @param project the project's checked name, which a refused id names
     * @return the asks
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no such object
     * @throws Refusal {@code InvalidName} for an id that is none
     */
    static Asks read(final HttpServletRequest request, final String project) {
        final SentBody.Draft<ManyFields.Draft> body;
        try {
            body = SentBody.of(request, SentBody.MOST).as(ManyFields::readDraft);
        } catch (final WorkRefusal invalid) {
            throw Edits.refused("", "", "The body is not one JSON object of its size.");
        }
        known(body, "");
        final List<FieldsOfMany.IssueAsk> issues = new ArrayList<>();
        for (final IssueFieldsSet.@Nullable Draft item :
                list(body, "issues", body.read().issues(), MOST_ISSUES)) {
            issues.add(issue(body, "issues[" + issues.size() + "]", item, project));
        }
        final List<FieldsOfMany.StoryAsk> stories = new ArrayList<>();
        for (final StoryPrioritySet.@Nullable Draft item :
                list(body, "stories", body.read().stories(), MOST_STORIES)) {
            stories.add(story(body, "stories[" + stories.size() + "]", item, project));
        }
        if (issues.isEmpty() && stories.isEmpty()) {
            throw Edits.refused("", "", "The body names no issue and no story.");
        }
        return new Asks(issues, stories);
    }

    private static <T> List<@Nullable T> list(
            final SentBody.Draft<?> body,
            final String name,
            final @Nullable List<@Nullable T> sent,
            final int most) {
        if (!body.holds(name)) {
            return List.of();
        }
        if (sent == null || sent.size() > most) {
            throw Edits.refused(
                    "", name, "The member " + name + " must be a list of at most " + most + ".");
        }
        return sent;
    }

    private static FieldsOfMany.IssueAsk issue(
            final SentBody.Draft<?> body,
            final String at,
            final IssueFieldsSet.@Nullable Draft item,
            final String project) {
        if (item == null) {
            throw noObject();
        }
        known(body, at);
        final String id = id(body, at, "issue", item.issue(), project);
        final Set<Fields.Field> named = EnumSet.noneOf(Fields.Field.class);
        @Nullable String priority = null;
        if (body.holds(at + ".priority")) {
            named.add(Fields.Field.PRIORITY);
            priority = priority(item.priority(), id);
        }
        final String size = EditRequests.value(item.size());
        if (body.holds(at + ".size")) {
            named.add(Fields.Field.SIZE);
            if (body.wrong(at + ".size") || size != null && !Fields.SIZES.contains(size)) {
                throw Edits.refused(id, "size", "The size must be XS, S, M, L, XL or null.");
            }
        }
        @Nullable String story = null;
        if (body.holds(at + ".story")) {
            story = id(body, at, "story", item.story(), project);
        }
        return new FieldsOfMany.IssueAsk(id, new Fields(named, size, null, priority, null), story);
    }

    private static FieldsOfMany.StoryAsk story(
            final SentBody.Draft<?> body,
            final String at,
            final StoryPrioritySet.@Nullable Draft item,
            final String project) {
        if (item == null) {
            throw noObject();
        }
        known(body, at);
        final String id = id(body, at, "story", item.story(), project);
        if (body.missing(at + ".priority")) {
            throw Edits.refused(id, "priority", "The body names no priority.");
        }
        return new FieldsOfMany.StoryAsk(id, priority(item.priority(), id));
    }

    private static String priority(final @Nullable Priority given, final String item) {
        if (given == null) {
            throw Edits.refused(
                    item, "priority", "The priority must be Highest, High, Medium, Low or Lowest.");
        }
        return given.text();
    }

    private static String id(
            final SentBody.Draft<?> body,
            final String at,
            final String name,
            final @Nullable String given,
            final String project) {
        if (body.missing(at + "." + name)) {
            throw Edits.refused("", name, "Each item names its " + name + ".");
        }
        try {
            final String text = given == null ? "" : given;
            return name.equals("story") ? Ids.story(text) : Ids.issue(text);
        } catch (final IllegalArgumentException invalid) {
            throw Refusal.invalidName(
                    "The " + name + " id is invalid.", Map.of("project", project));
        }
    }

    private static RuntimeException noObject() {
        return Edits.refused("", "", "The body must hold JSON objects of the described form.");
    }

    private static void known(final SentBody.Draft<?> body, final String at) {
        if (body.unknown(at)) {
            // The unknown member's name is the caller's, so it is not repeated.
            throw Edits.refused("", "", "The body holds a member it does not take.");
        }
    }
}
