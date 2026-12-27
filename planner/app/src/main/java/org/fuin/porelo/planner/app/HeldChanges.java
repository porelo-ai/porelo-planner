package org.fuin.porelo.planner.app;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.contracts.planner.HeldChange;
import org.fuin.porelo.planner.core.HeldValues;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.issues.AttachmentLinks;
import org.jspecify.annotations.Nullable;

/**
 * What a held command would change, field by field, beside the value the board held at its last
 * read: each field by the name its item carries it under on the board, a value the board does not
 * hold by its own name and without a value now. An issue's state the issue has passed in the
 * workflow's order since the command was judged is told as a move back.
 */
final class HeldChanges {

    /** The board's names of the fields a command sets, as the outbox names them. */
    private static final Map<String, String> FIELDS =
            Map.of(
                    "SIZE", "size",
                    "PRIORITY", "priority",
                    "ESTIMATE", "estimateMinutes",
                    "RANK", "rank");

    /** The board held now, or null where no value now is asked for. */
    private final @Nullable Board board;

    private final @Nullable String readAt;

    /** The workflow's states in their order, which an issue's state is judged by. */
    private final List<String> order;

    private final List<HeldChange> changes = new ArrayList<>();

    /** How each change stands beside the board, in the changes' order. */
    private final List<HeldValues.Verdict> verdicts = new ArrayList<>();

    private HeldChanges(final @Nullable Board board, final Optional<Instant> readAt) {
        this.board = board;
        this.readAt = readAt.map(Instant::toString).orElse(null);
        this.order = board == null ? List.of() : board.workflow().states();
    }

    /**
     * Whether the board already holds everything a command would write, so its save has nothing
     * left to write: a move or a setting of fields whose every change equals the value read, or is
     * an issue's state the issue has passed. A command of any other kind, one with a reason, and
     * one with a change not read are never settled.
     *
     * @param told the command with its changes
     * @param board the board held now
     * @param readAt when that board was read, or empty when the store tells no time
     * @return true when nothing of it is left to write
     */
    static boolean settled(
            final CommandOutbox.Told told, final Board board, final Optional<Instant> readAt) {
        return settled(told, board, readAt, java.util.Set.of());
    }

    /**
     * Whether the board leaves a command nothing to write, as {@link #settled(CommandOutbox.Told,
     * Board, Optional)} tells, for a command of a save whose moves ended the building of the issues
     * given. Its setting of an issue's blockers, which only takes those issues away, is settled
     * once the issue moved since and none of them blocks it any more, so a newer blocker stays.
     *
     * @param told the command with its changes
     * @param board the board held now
     * @param readAt when that board was read, or empty when the store tells no time
     * @param freed the issues the command's own save moved
     * @return true when nothing of it is left to write
     */
    static boolean settled(
            final CommandOutbox.Told told,
            final Board board,
            final Optional<Instant> readAt,
            final java.util.Set<String> freed) {
        if (told.kind().equals("blockers")) {
            return readAt.isPresent() && unblocked(told, board, freed);
        }
        if (!java.util.Set.of("write", "fields").contains(told.kind())) {
            return false;
        }
        final HeldChanges of = new HeldChanges(board, readAt);
        of.add(told);
        return !of.verdicts.isEmpty()
                && of.verdicts.stream().noneMatch(v -> v == HeldValues.Verdict.OPEN);
    }

    /**
     * Whether an issue a command moves stands in a state past the one it would write. Of a write
     * the tracker did not tell that says nothing: the issue may have passed the state by that write
     * and a later move, or never have stood in it.
     *
     * @param told the command with its changes
     * @param board the board held now
     * @param readAt when that board was read, or empty when the store tells no time
     * @return true when one of its issues has passed its state
     */
    static boolean passed(
            final CommandOutbox.Told told, final Board board, final Optional<Instant> readAt) {
        if (!told.kind().equals("write")) {
            return false;
        }
        final HeldChanges of = new HeldChanges(board, readAt);
        of.add(told);
        return of.verdicts.contains(HeldValues.Verdict.PASSED);
    }

    /**
     * Whether a setting of an issue's blockers has nothing left to do: they stand as it sets them,
     * or the issue moved since and what it would still change is done or overtaken. Any blocker it
     * does not name that still stands keeps it held, unless its own save only took others away.
     */
    private static boolean unblocked(
            final CommandOutbox.Told told, final Board board, final java.util.Set<String> freed) {
        final Issue issue = board.issue(told.target()).orElse(null);
        if (issue == null) {
            return false;
        }
        final java.util.Set<String> now = new java.util.HashSet<>(issue.blockedBy());
        final java.util.Set<String> wanted = new java.util.HashSet<>(told.changes().ids());
        if (now.equals(wanted)) {
            return true;
        }
        final String judged = told.judged().get(issue.id());
        if (judged == null || judged.equals(issue.version().value())) {
            return false;
        }
        if (!freed.isEmpty() && freed.stream().noneMatch(wanted::contains)) {
            return freed.stream().noneMatch(now::contains);
        }
        return wanted.containsAll(now)
                && wanted.stream()
                        .filter(each -> !now.contains(each))
                        .allMatch(
                                each ->
                                        board.issue(each)
                                                .filter(
                                                        one ->
                                                                board.workflow()
                                                                        .closed()
                                                                        .contains(one.state()))
                                                .isPresent());
    }

    /**
     * The fields a command would change, in its changes' order.
     *
     * @param told the command with its changes
     * @param board the board held now
     * @param readAt when that board was read, or empty when the store tells no time
     * @return the changes; empty for a command that changes no field of an item
     */
    static List<HeldChange> of(
            final CommandOutbox.Told told, final Board board, final Optional<Instant> readAt) {
        final HeldChanges of = new HeldChanges(board, readAt);
        of.add(told);
        return List.copyOf(of.changes);
    }

    /**
     * The fields a command would change and the values it would write, told without any value now:
     * what a command is, whatever the board holds.
     *
     * @param told the command with its changes
     * @return the changes; empty for a command that changes no field of an item
     */
    static List<HeldChange> of(final CommandOutbox.Told told) {
        final HeldChanges of = new HeldChanges(null, Optional.empty());
        of.add(told);
        return List.copyOf(of.changes);
    }

    private void add(final CommandOutbox.Told told) {
        final CommandOutbox.Changes data = told.changes();
        switch (told.kind()) {
            case "write" -> {
                data.issueStates()
                        .forEach(
                                (id, to) ->
                                        held(
                                                id,
                                                "state",
                                                to,
                                                issueState(id),
                                                moved(told, id) ? order : List.of()));
                data.storyStates().forEach((id, to) -> held(id, "state", to, storyState(id)));
                data.workers().forEach((id, to) -> held(id, "worker", to, worker(id)));
                data.priorities().forEach((id, to) -> held(id, "priority", to, priority(id)));
                // A write keeps each issue's plan in its values; an empty one clears the field.
                data.values().forEach((id, to) -> held(id, "plan", to, plan(id)));
                data.issueReasons().forEach((id, reason) -> unheld(id, "reason", reason.text()));
                data.storyReasons().forEach((id, reason) -> unheld(id, "reason", reason.text()));
            }
            case "fields" -> {
                final String id = told.target();
                final Issue issue = issue(id);
                data.values()
                        .forEach(
                                (name, to) -> {
                                    final String field = FIELDS.get(name);
                                    if (field == null) {
                                        return;
                                    }
                                    switch (field) {
                                        case "size" ->
                                                held(
                                                        id,
                                                        field,
                                                        to,
                                                        issue == null
                                                                ? null
                                                                : Now.of(issue.size()));
                                        case "priority" ->
                                                held(
                                                        id,
                                                        field,
                                                        to,
                                                        issue == null
                                                                ? null
                                                                : Now.of(issue.priority()));
                                        case "estimateMinutes" ->
                                                held(
                                                        id,
                                                        field,
                                                        to,
                                                        issue == null
                                                                ? null
                                                                : Now.of(
                                                                        minutes(issue.estimate())));
                                        default -> unheld(id, field, to);
                                    }
                                });
            }
            case "text" -> {
                final String id = told.target();
                final String title = data.values().get("title");
                if (title != null) {
                    held(id, "title", title, title(id));
                }
                data.parts()
                        .forEach(
                                (part, to) -> {
                                    if (part.startsWith(CommandOutbox.SECTION)) {
                                        final String heading =
                                                part.substring(CommandOutbox.SECTION.length());
                                        final String as =
                                                data.values().get(CommandOutbox.AS + heading);
                                        if (as != null) {
                                            unheld(id, "heading:" + heading, as);
                                        }
                                        unheld(id, part, to);
                                    } else if (part.startsWith(CommandOutbox.PARAGRAPH)) {
                                        unheld(
                                                id,
                                                CommandOutbox.PARAGRAPH
                                                        + java.util.Objects.requireNonNull(
                                                                data.values().get(part)),
                                                to);
                                    } else {
                                        unheld(id, camel(part), to);
                                    }
                                });
                data.removed().forEach(part -> unheld(id, camel(part), ""));
                switch (OutboxStates.attachment(data.values())) {
                    case null -> {
                        // This edit leaves the attachments.
                    }
                    case AttachmentEdit.Add add ->
                            unheld(id, CommandOutbox.ATTACHMENT, AttachmentLinks.name(add));
                    case AttachmentEdit.Remove remove ->
                            held(
                                    id,
                                    CommandOutbox.ATTACHMENT,
                                    "",
                                    issue(id) == null && story(id) == null
                                            ? null
                                            : Now.of(AttachmentLinks.name(remove)));
                }
                if (data.labelsSet()) {
                    // The write sets the topic labels alone and keeps every other label.
                    held(
                            id,
                            "labels",
                            String.join(", ", TopicLabels.topicOf(data.labels())),
                            labels(id));
                }
            }
            case "blockers" -> {
                final Issue issue = issue(told.target());
                held(
                        told.target(),
                        "blockedBy",
                        String.join(", ", data.ids()),
                        issue == null ? null : Now.of(String.join(", ", issue.blockedBy())));
            }
            case "storyIssues" -> {
                final Story story = story(told.target());
                held(
                        told.target(),
                        "issues",
                        String.join(", ", data.ids()),
                        story == null || !story.issuesWhole()
                                ? null
                                : Now.of(String.join(", ", story.issues())));
            }
            default -> {
                // A comment, a new item or a repository's labels change no field of an item.
            }
        }
    }

    /** A field the board holds: its value now, when its item was read. */
    private void held(
            final String target, final String field, final String saved, final @Nullable Now now) {
        held(target, field, saved, now, List.of());
    }

    /**
     * A field the board holds, judged by the workflow's order where it is an issue's state, which
     * alone an item can pass.
     */
    private void held(
            final String target,
            final String field,
            final String saved,
            final @Nullable Now now,
            final List<String> states) {
        if (now == null || readAt == null) {
            unheld(target, field, saved);
            return;
        }
        final HeldValues.Verdict verdict = HeldValues.of(states, saved, now.value(), true);
        changes.add(
                new HeldChange(
                        target,
                        field,
                        now.value(),
                        now.value() == null ? Boolean.TRUE : null,
                        readAt,
                        saved.isEmpty() ? null : saved,
                        verdict == HeldValues.Verdict.PASSED ? Boolean.TRUE : null));
        verdicts.add(verdict);
    }

    /**
     * Whether the item moved after the command was judged: its version on the board is not the one
     * the command was judged on. Only then can its state have been passed; at the same version the
     * board still shows the item as it stood when the person saved, so a move back the person made
     * on purpose is never taken as passed. An item whose version was not kept has not moved.
     */
    private boolean moved(final CommandOutbox.Told told, final String id) {
        final String judged = told.judged().get(id);
        final Issue issue = issue(id);
        return judged != null && issue != null && !issue.version().value().equals(judged);
    }

    /** A field whose value now is not known. */
    private void unheld(final String target, final String field, final String saved) {
        changes.add(
                new HeldChange(
                        target, field, null, null, null, saved.isEmpty() ? null : saved, null));
        verdicts.add(HeldValues.Verdict.OPEN);
    }

    /** An estimate as the outbox writes it, in whole minutes; null for none. */
    private static @Nullable String minutes(final @Nullable Double estimate) {
        if (estimate == null) {
            return null;
        }
        return estimate == Math.rint(estimate)
                ? Long.toString(estimate.longValue())
                : estimate.toString();
    }

    /**
     * A value the board held at its read.
     *
     * @param value the value, or null when it was read empty
     */
    private record Now(@Nullable String value) {

        static Now of(final @Nullable String value) {
            return new Now(value == null || value.isEmpty() ? null : value);
        }
    }

    private @Nullable Now issueState(final String id) {
        final Issue issue = issue(id);
        return issue == null ? null : Now.of(issue.state());
    }

    private @Nullable Now storyState(final String id) {
        final Story story = story(id);
        return story == null ? null : Now.of(story.state());
    }

    private @Nullable Now worker(final String id) {
        final Issue issue = issue(id);
        return issue == null ? null : Now.of(issue.worker().name());
    }

    private @Nullable Now plan(final String id) {
        final Issue issue = issue(id);
        return issue == null ? null : Now.of(issue.plan());
    }

    private @Nullable Now priority(final String id) {
        final Story story = story(id);
        if (story != null) {
            return Now.of(story.priority());
        }
        final Issue issue = issue(id);
        return issue == null ? null : Now.of(issue.priority());
    }

    private @Nullable Now title(final String id) {
        final Story story = story(id);
        if (story != null) {
            return Now.of(story.title());
        }
        final Issue issue = issue(id);
        return issue == null ? null : Now.of(issue.title());
    }

    /** An item's topic labels: the others are kept by a write of labels, so never shown. */
    private @Nullable Now labels(final String id) {
        final Story story = story(id);
        if (story != null) {
            return Now.of(String.join(", ", TopicLabels.topicOf(story.labels())));
        }
        final Issue issue = issue(id);
        return issue == null
                ? null
                : Now.of(String.join(", ", TopicLabels.topicOf(issue.labels())));
    }

    private @Nullable Issue issue(final String id) {
        final Board held = board;
        if (held == null) {
            return null;
        }
        final List<Issue> found = BoardIndex.of(held).issues(id);
        return found.isEmpty() ? null : found.getFirst();
    }

    private @Nullable Story story(final String id) {
        final Board held = board;
        if (held == null) {
            return null;
        }
        final List<Story> found = BoardIndex.of(held).storiesById(id);
        return found.isEmpty() ? null : found.getFirst();
    }

    /** A text part's name as a field's: {@code WHAT_MUST_BE_TRUE} as {@code whatMustBeTrue}. */
    static String camel(final String part) {
        final StringBuilder name = new StringBuilder();
        boolean upper = false;
        for (final char c : part.toLowerCase(Locale.ROOT).toCharArray()) {
            if (c == '_') {
                upper = true;
            } else {
                name.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return name.toString();
    }
}
