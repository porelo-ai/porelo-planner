package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.planner.BoardChange;
import org.fuin.porelo.contracts.planner.ItemUpdate;
import org.fuin.porelo.contracts.planner.ItemUpdateParts;
import org.fuin.porelo.contracts.planner.Priority;
import org.fuin.porelo.contracts.planner.TextParts;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * Reads a board change as the contract describes it, strictly: a member it does not take, a bound
 * broken, a key named twice or the same as an id of the board, or an issue changed twice refuses
 * the whole body as {@code EditNotAllowed} before anything is judged or written.
 */
final class BoardChangeRequests {

    /** The most new issues, and the most changed issues, one change holds. */
    static final int MOST_ITEMS = 100;

    /** The most blockers one item names. */
    static final int MOST_BLOCKERS = Takes.LIST;

    private static final int LONGEST_TITLE = Takes.TITLE;

    private static final int LONGEST_REFERENCE = 200;

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private BoardChangeRequests() {}

    /**
     * A board change: new issues, then changes of existing issues.
     *
     * @param creates the new issues, in the order sent
     * @param updates the changes of existing issues, in the order sent
     * @param confirm true when the caller confirmed the lines that name who asked for them, null
     *     when it did not
     */
    record Change(List<NewItem> creates, List<Update> updates, @Nullable Boolean confirm) {}

    /**
     * One new issue.
     *
     * @param key the caller's key of it
     * @param repository the repository it is made in
     * @param title its title
     * @param parts its text by parts, What must be true among them
     * @param size its size, or null for none
     * @param estimateMinutes its estimate in minutes, or null for none
     * @param state the state it is made in, or null for the workflow's first
     * @param priority its priority, or null for none
     * @param worker who works it, or null for the planner's default
     * @param story the story it is hung into, an id or key, or null for none
     * @param blockedBy its blockers, each an id or key
     */
    record NewItem(
            String key,
            String repository,
            String title,
            Map<TextEdit.Part, String> parts,
            @Nullable String size,
            @Nullable Integer estimateMinutes,
            @Nullable String state,
            @Nullable String priority,
            @Nullable Worker worker,
            @Nullable String story,
            List<String> blockedBy) {}

    /**
     * A size an update names: a size, or null to remove it.
     *
     * @param value the size, or null
     */
    record Size(@Nullable String value) {}

    /**
     * The changes of one existing issue; a member left out stays as it is.
     *
     * @param issue the issue's id
     * @param title its new title, or null to keep it
     * @param parts the parts written and removed, or null to keep its text
     * @param size its new size, or null to keep it
     * @param estimateMinutes its new estimate in minutes, or null to keep it
     * @param through the states it passes before {@code state}, in order, or null for one step
     * @param state the state it moves to, or null to keep it
     * @param priority its new priority, or null to keep it
     * @param worker who works it from now, or null to keep it
     * @param story the story it is hung into, an id or key, or null to keep it
     * @param blockedBy its whole new list of blockers, each an id or key, or null to keep it
     */
    record Update(
            String issue,
            @Nullable String title,
            @Nullable TextEdit parts,
            @Nullable Size size,
            @Nullable Estimate estimateMinutes,
            @Nullable List<String> through,
            @Nullable String state,
            @Nullable String priority,
            @Nullable Worker worker,
            @Nullable String story,
            @Nullable List<String> blockedBy) {}

    /**
     * An estimate an update names: minutes within the bounds setIssueFields takes, or null to clear
     * it.
     *
     * @param minutes the estimate in minutes, or null
     */
    record Estimate(@Nullable Integer minutes) {}

    /**
     * Reads a board change of at most {@link AccessFilter#MOST_BODY} bytes.
     *
     * @param request the request
     * @param board the board as it stands, read only when the body holds a new issue
     * @return the change
     * @throws org.fuin.porelo.planner.core.Moves.Refused {@code EditNotAllowed} for a body that is
     *     no board change, one naming a key twice or a key the board holds as an id, or one
     *     changing an issue twice
     */
    static Change change(final HttpServletRequest request, final Supplier<Board> board) {
        final SentBody.Draft<BoardChange.Draft> body;
        try {
            body = SentBody.of(request, AccessFilter.MOST_BODY).as(BoardChange::readDraft);
        } catch (final WorkRefusal invalid) {
            throw refused("", "The body is not one JSON object of its size.");
        }
        known(body, "");
        final List<NewItem> creates = new ArrayList<>();
        for (final org.fuin.porelo.contracts.planner.NewItem.@Nullable Draft item :
                list(body, "creates", "creates", body.read().creates(), MOST_ITEMS)) {
            creates.add(newItem(body, "creates[" + creates.size() + "]", item));
        }
        final List<Update> updates = new ArrayList<>();
        for (final ItemUpdate.@Nullable Draft item :
                list(body, "updates", "updates", body.read().updates(), MOST_ITEMS)) {
            updates.add(update(body, "updates[" + updates.size() + "]", item));
        }
        if (creates.isEmpty() && updates.isEmpty()) {
            throw refused("", "The body names no new and no changed issue.");
        }
        final Set<String> keys = new HashSet<>();
        for (final NewItem item : creates) {
            if (!keys.add(item.key())) {
                throw refused("key", "A key is named twice.");
            }
        }
        final Set<String> changed = new HashSet<>();
        for (final Update item : updates) {
            if (!changed.add(item.issue())) {
                // The answer names every item once, so one issue is not changed twice.
                throw refused("issue", "An issue is changed twice.");
            }
        }
        if (!keys.isEmpty()) {
            final Board held = board.get();
            for (final String key : keys) {
                if (held.issue(key).isPresent() || held.story(key).isPresent()) {
                    // A reference names a key before the board's item, so no key shadows an id.
                    throw refused("key", "A key is never an id of the board.");
                }
            }
        }
        final Boolean confirm = body.read().confirm();
        if (body.holds("confirm") && confirm == null) {
            throw refused("confirm", "The member confirm must be a boolean.");
        }
        return new Change(
                List.copyOf(creates),
                List.copyOf(updates),
                Boolean.TRUE.equals(confirm) ? Boolean.TRUE : null);
    }

    private static NewItem newItem(
            final SentBody.Draft<?> body,
            final String at,
            final org.fuin.porelo.contracts.planner.NewItem.@Nullable Draft item) {
        if (item == null) {
            throw noObject();
        }
        known(body, at);
        final String key = required(body, at, "key", item.key());
        if (!KEY.matcher(key).matches()) {
            throw refused("key", "A key is 1 to 64 letters, digits, '_' or '-'.");
        }
        final String repository = required(body, at, "repository", item.repository());
        final String title = title(required(body, at, "title", item.title()));
        if (body.missing(at + ".parts")) {
            throw refused("parts", "A new issue names its parts.");
        }
        final TextParts.Draft parts = item.parts();
        final Map<TextEdit.Part, String> written = new EnumMap<>(TextEdit.Part.class);
        final Set<TextEdit.Part> removed = EnumSet.noneOf(TextEdit.Part.class);
        parts(
                body,
                at + ".parts",
                part -> parts == null ? null : newPart(parts, part),
                written,
                removed);
        if (!removed.isEmpty() || !written.containsKey(TextEdit.Part.WHAT_MUST_BE_TRUE)) {
            throw refused("parts", "A new issue's parts are texts, What must be true among them.");
        }
        final org.fuin.porelo.contracts.planner.Size size = item.size();
        if (body.noSuchWord(at + ".size")) {
            throw refused("size", "The size must be XS, S, M, L or XL.");
        }
        return new NewItem(
                key,
                repository,
                title,
                Map.copyOf(written),
                optional(body, at, "size", size == null ? null : size.text()),
                newEstimate(body, at, item.estimateMinutes()),
                state(optional(body, at, "state", item.state())),
                priority(body, at, item.priority()),
                worker(body, at, item.worker()),
                reference(optional(body, at, "story", item.story()), "story"),
                references(body, at, item.blockedBy()));
    }

    private static Update update(
            final SentBody.Draft<?> body, final String at, final ItemUpdate.@Nullable Draft item) {
        if (item == null) {
            throw noObject();
        }
        known(body, at);
        final String issue;
        try {
            issue = Ids.issue(required(body, at, "issue", item.issue()));
        } catch (final IllegalArgumentException invalid) {
            throw refused("issue", "The issue must be an issue's id.");
        }
        final @Nullable String title = optional(body, at, "title", item.title());
        @Nullable TextEdit parts = null;
        if (body.holds(at + ".parts")) {
            final ItemUpdateParts.Draft sent = item.parts();
            final Map<TextEdit.Part, String> written = new EnumMap<>(TextEdit.Part.class);
            final Set<TextEdit.Part> removed = EnumSet.noneOf(TextEdit.Part.class);
            parts(
                    body,
                    at + ".parts",
                    part -> sent == null ? null : changedPart(sent, part),
                    written,
                    removed);
            parts = new TextEdit(TextEdit.Kind.ISSUE, null, written, removed);
        }
        @Nullable Size size = null;
        if (body.holds(at + ".size")) {
            final String value = EditRequests.value(item.size());
            if (body.wrong(at + ".size") || value != null && !Fields.SIZES.contains(value)) {
                throw refused("size", "The size must be XS, S, M, L, XL or null.");
            }
            size = new Size(value);
        }
        @Nullable List<String> through = null;
        if (body.holds(at + ".through")) {
            through = EditRequests.through(item.through());
            if (through == null || !body.holds(at + ".state")) {
                throw refused(
                        "through",
                        "The states passed must be a list of at most "
                                + EditRequests.MOST_THROUGH
                                + " states' names, beside the state the issue moves to.");
            }
        }
        return new Update(
                issue,
                title == null ? null : title(title),
                parts,
                size,
                estimate(body, at, EditRequests.value(item.estimateMinutes())),
                through,
                state(optional(body, at, "state", item.state())),
                priority(body, at, item.priority()),
                worker(body, at, item.worker()),
                reference(optional(body, at, "story", item.story()), "story"),
                body.holds(at + ".blockedBy") ? references(body, at, item.blockedBy()) : null);
    }

    private static @Nullable String newPart(final TextParts.Draft parts, final TextEdit.Part part) {
        return switch (part) {
            case COVERS -> parts.covers();
            case WHY_THIS_SIZE -> parts.whyThisSize();
            case WHAT_MUST_BE_TRUE -> parts.whatMustBeTrue();
            case PLAN -> parts.plan();
            case ACCEPTANCE -> parts.acceptance();
            case OPEN_QUESTIONS -> parts.openQuestions();
            case TO_BE_CHECKED -> parts.toBeChecked();
            case FINDINGS -> parts.findings();
            case GAIN, TEST -> null;
        };
    }

    private static @Nullable String changedPart(
            final ItemUpdateParts.Draft parts, final TextEdit.Part part) {
        return switch (part) {
            case COVERS -> parts.covers();
            case WHY_THIS_SIZE -> EditRequests.value(parts.whyThisSize());
            case WHAT_MUST_BE_TRUE -> parts.whatMustBeTrue();
            case PLAN -> EditRequests.value(parts.plan());
            case ACCEPTANCE -> EditRequests.value(parts.acceptance());
            case OPEN_QUESTIONS -> EditRequests.value(parts.openQuestions());
            case TO_BE_CHECKED -> EditRequests.value(parts.toBeChecked());
            case FINDINGS -> EditRequests.value(parts.findings());
            case GAIN, TEST -> null;
        };
    }

    /** A new issue's estimate: minutes within the bounds an update takes, or none. */
    private static @Nullable Integer newEstimate(
            final SentBody.Draft<?> body, final String at, final @Nullable Long minutes) {
        final @Nullable Estimate asked = estimate(body, at, minutes);
        if (asked != null && asked.minutes() == null) {
            throw refused(
                    "estimateMinutes",
                    "The estimate must be a whole number of 1 to "
                            + Fields.MOST_ESTIMATE
                            + " minutes.");
        }
        return asked == null ? null : asked.minutes();
    }

    private static @Nullable Estimate estimate(
            final SentBody.Draft<?> body, final String at, final @Nullable Long minutes) {
        if (!body.holds(at + ".estimateMinutes")) {
            return null;
        }
        if (body.wrong(at + ".estimateMinutes")
                || minutes != null && (minutes < 1 || minutes > Fields.MOST_ESTIMATE)) {
            throw refused(
                    "estimateMinutes",
                    "The estimate must be a whole number of 1 to "
                            + Fields.MOST_ESTIMATE
                            + " minutes, or null.");
        }
        return new Estimate(minutes == null ? null : minutes.intValue());
    }

    /** Takes the parts in the order sent, so the first one refused is the first one sent. */
    private static void parts(
            final SentBody.Draft<?> body,
            final String at,
            final Function<TextEdit.Part, @Nullable String> texts,
            final Map<TextEdit.Part, String> written,
            final Set<TextEdit.Part> removed) {
        if (body.isNull(at) || body.wrong(at)) {
            throw refused("parts", "The parts must be one JSON object.");
        }
        for (final String name : body.names(at)) {
            final TextEdit.Part part = EditRequests.ISSUE_PARTS.get(name);
            if (part == null) {
                // The unknown member's name is the caller's, so it is not repeated.
                throw refused("parts", "The parts hold a member they do not take.");
            }
            final String text = texts.apply(part);
            if (text != null) {
                written.put(part, text);
            } else if (!body.isNull(at + "." + name)) {
                throw refused(name, "The member " + name + " must be a text or null.");
            } else if (!part.removable()) {
                throw refused(name, "The member " + name + " is never removed.");
            } else {
                removed.add(part);
            }
        }
    }

    private static <T> List<@Nullable T> list(
            final SentBody.Draft<?> body,
            final String place,
            final String name,
            final @Nullable List<@Nullable T> sent,
            final int most) {
        if (!body.holds(place)) {
            return List.of();
        }
        if (sent == null || sent.size() > most) {
            throw refused(name, "The member " + name + " must be a list of at most " + most + ".");
        }
        return sent;
    }

    private static List<String> references(
            final SentBody.Draft<?> body,
            final String at,
            final @Nullable List<@Nullable String> sent) {
        final List<String> references = new ArrayList<>();
        for (final @Nullable String reference :
                list(body, at + ".blockedBy", "blockedBy", sent, MOST_BLOCKERS)) {
            if (reference == null) {
                throw refused("blockedBy", "Each blocker must be an id or a key.");
            }
            reference(reference, "blockedBy");
            references.add(reference);
        }
        return List.copyOf(references);
    }

    private static @Nullable String reference(final @Nullable String reference, final String name) {
        if (reference != null && (reference.isEmpty() || reference.length() > LONGEST_REFERENCE)) {
            throw refused(name, "A reference is 1 to 200 characters.");
        }
        return reference;
    }

    private static String title(final String title) {
        if (title.isEmpty() || title.codePointCount(0, title.length()) > LONGEST_TITLE) {
            throw refused("title", "The title is 1 to " + LONGEST_TITLE + " characters.");
        }
        return title;
    }

    private static @Nullable String state(final @Nullable String state) {
        if (state != null && !BoardController.STATE.matcher(state).matches()) {
            throw refused("state", "The state must be a state's name.");
        }
        return state;
    }

    private static @Nullable String priority(
            final SentBody.Draft<?> body, final String at, final @Nullable Priority priority) {
        if (body.noSuchWord(at + ".priority")) {
            throw refused("priority", "The priority must be Highest to Lowest.");
        }
        return optional(body, at, "priority", priority == null ? null : priority.text());
    }

    private static @Nullable Worker worker(
            final SentBody.Draft<?> body,
            final String at,
            final org.fuin.porelo.contracts.planner.@Nullable Worker worker) {
        if (body.noSuchWord(at + ".worker")) {
            throw refused("worker", "The worker must be AGENT or MANUAL.");
        }
        optional(body, at, "worker", worker == null ? null : worker.text());
        return worker == null ? null : TrackerRequests.worker(worker);
    }

    private static RuntimeException noObject() {
        return refused("", "Each item must be one JSON object.");
    }

    private static void known(final SentBody.Draft<?> body, final String at) {
        if (body.unknown(at)) {
            // The unknown member's name is the caller's, so it is not repeated.
            throw refused("", "The body holds a member it does not take.");
        }
    }

    private static String required(
            final SentBody.Draft<?> body,
            final String at,
            final String name,
            final @Nullable String read) {
        final @Nullable String value = optional(body, at, name, read);
        if (value == null) {
            throw refused(name, "The item names no " + name + ".");
        }
        return value;
    }

    private static @Nullable String optional(
            final SentBody.Draft<?> body,
            final String at,
            final String name,
            final @Nullable String read) {
        if (read == null && body.holds(at + "." + name)) {
            throw refused(name, "The member " + name + " must be a text.");
        }
        return read;
    }

    private static RuntimeException refused(final String field, final String reason) {
        return Edits.refused("", field, reason);
    }
}
