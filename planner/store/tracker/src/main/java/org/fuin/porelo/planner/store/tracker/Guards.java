package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.command.Expectation;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.IssueId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.issues.FieldNames;

/**
 * What a batch expects to still stand: the parts its commands write, which a change since the
 * window saw the issue must not have made, and the parts its rules read. The board's order is never
 * one of them, so a reordering is never a conflict.
 */
final class Guards {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Guards.class);

    private static final Part RANK_FIELD = new Part.BoardField(new FieldName(FieldNames.RANK));

    /**
     * Stands for the whole issue in what a command guards: every part, and the comments the tracker
     * counts as a change to it. It never leaves this class; an expectation names it by no parts at
     * all. A name no tracker's field has keeps it apart from every real part.
     */
    static final Part WHOLE = new Part.BoardField(new FieldName("\u0000whole issue"));

    private Guards() {}

    /**
     * Answers the parts the commands write, by issue, with the parts their links change on the
     * issues beside them: the parent of a child that joins or leaves, and the children of the
     * parent it leaves.
     *
     * @param commands the commands of a batch
     * @param seen what the window saw
     * @return the parts, by existing issue
     */
    static Map<IssueRef, Set<Part>> written(final List<Command> commands, final Seen seen) {
        final Map<IssueRef, Set<Part>> parts = new LinkedHashMap<>();
        for (final Command command : commands) {
            if (command instanceof Command.Edit edit && edit.issue() instanceof IssueRef ref) {
                add(parts, ref, edit.part());
            }
            if (command instanceof Command.AddComment comment
                    && comment.issue() instanceof IssueRef ref) {
                // A comment writes no part, yet it changes the issue a whole guard expects.
                parts.computeIfAbsent(ref, r -> new LinkedHashSet<>());
            }
            if (command instanceof Command.SetChildren set) {
                children(parts, set, seen);
            }
        }
        return parts;
    }

    /**
     * Answers what the commands guard of the issues they write: the parts they write and, for a
     * board field or a column written, that the issue still stands on the board, since such a write
     * puts an issue a person took off the board back on it.
     *
     * @param commands the commands of a batch
     * @param seen what the window saw
     * @return the parts, by existing issue
     */
    static Map<IssueRef, Set<Part>> guarded(final List<Command> commands, final Seen seen) {
        final Map<IssueRef, Set<Part>> parts = new LinkedHashMap<>();
        written(commands, seen).forEach((ref, each) -> each.forEach(p -> add(parts, ref, p)));
        for (final Command command : commands) {
            if (command instanceof Command.Edit edit && edit.issue() instanceof IssueRef ref) {
                add(parts, ref, Part.Own.ON_BOARD);
            }
        }
        return parts;
    }

    private static void children(
            final Map<IssueRef, Set<Part>> parts, final Command.SetChildren set, final Seen seen) {
        final List<IssueRef> current = new ArrayList<>();
        final String parentId = set.issue() instanceof IssueRef ref ? seen.idOf(ref) : null;
        if (parentId != null) {
            current.addAll(seen.issue(parentId).children());
        }
        final List<IssueRef> now = new ArrayList<>();
        switch (set.children()) {
            case Members.Exactly<IssueId> exactly -> exactly.all().forEach(c -> refOf(c, now));
            case Members.Changed<IssueId> changed -> {
                now.addAll(current);
                changed.added().forEach(c -> refOf(c, now));
                now.removeAll(
                        changed.removed().stream()
                                .filter(IssueRef.class::isInstance)
                                .map(IssueRef.class::cast)
                                .toList());
            }
        }
        final Set<IssueRef> moved = new LinkedHashSet<>(current);
        moved.addAll(now);
        for (final IssueRef child : moved) {
            final boolean was = current.contains(child);
            final boolean is = now.contains(child);
            if (was == is) {
                continue;
            }
            add(parts, child, Part.Own.PARENT);
            final String childId = seen.idOf(child);
            final IssueRef holder = childId == null ? null : seen.issue(childId).parent();
            if (is && holder != null && !holder.equals(set.issue())) {
                add(parts, holder, Part.Own.CHILDREN);
            }
        }
    }

    private static void refOf(final IssueId id, final List<IssueRef> into) {
        if (id instanceof IssueRef ref && !into.contains(ref)) {
            into.add(ref);
        }
    }

    /**
     * Joins what several commands guard into the expectations of one batch, each on the version the
     * window saw.
     *
     * @param guarded the parts each command guards, by issue
     * @param seen what the window saw
     * @return one expectation for each issue with a part to guard
     */
    static List<Expectation> expectations(
            final List<Map<IssueRef, Set<Part>>> guarded, final Seen seen) {
        final Map<IssueRef, Set<Part>> joined = new LinkedHashMap<>();
        guarded.forEach(
                map -> map.forEach((ref, parts) -> parts.forEach(p -> add(joined, ref, p))));
        final List<Expectation> expectations = new ArrayList<>();
        joined.forEach(
                (ref, parts) -> {
                    final String id = seen.idOf(ref);
                    if (id != null && !parts.isEmpty()) {
                        final org.fuin.porelo.issues.api.model.Issue issue = seen.issue(id);
                        final Set<Part> filled = seen.filledParts(issue);
                        if (filled.isEmpty()) {
                            expectations.add(
                                    new Expectation(
                                            ref,
                                            issue.version(),
                                            parts.contains(WHOLE) ? Set.of() : parts));
                        } else {
                            if (guardsFilled(parts, filled)) {
                                // Its version lacks what is guarded: it is read first, and the
                                // write judged on that read or refused.
                                seen.readFirst(ref);
                            }
                            final Set<Part> expected = new LinkedHashSet<>(parts);
                            expected.removeAll(filled);
                            if (!expected.isEmpty()) {
                                expectations.add(new Expectation(ref, issue.version(), expected));
                            }
                        }
                    }
                });
        return expectations;
    }

    /**
     * Whether a guard asks for a part a save filled in, or the whole issue: the issue's version
     * lacks it, so it cannot be expected unread. The place on the project alone needs no read: the
     * save put the issue there.
     */
    private static boolean guardsFilled(final Set<Part> parts, final Set<Part> filled) {
        return parts.contains(WHOLE)
                || filled.contains(Part.Own.ON_BOARD)
                        && parts.stream()
                                .anyMatch(
                                        part ->
                                                part == Part.Own.COLUMN
                                                        || part instanceof Part.BoardField)
                || filled.stream()
                        .anyMatch(part -> part != Part.Own.ON_BOARD && parts.contains(part));
    }

    /**
     * Whether an issue a command guards moved between what the window saw and what the board holds:
     * the version the command was judged on is not the one shown of the issue held, since a look
     * laid a change on the board meanwhile. Guarded on the version held, the save would write over
     * that change unseen. An issue the command names no version of is guarded on the one held.
     *
     * @param issues the issues the command guards
     * @param basis the versions the command was judged on, as the window was shown them
     * @param seen the issues held, which the expectations are taken from
     * @return true when one of them moved
     */
    static boolean moved(final Set<IssueRef> issues, final Basis basis, final Seen seen) {
        for (final IssueRef ref : issues) {
            final String id = seen.idOf(ref);
            if (id == null || !seen.issue(id).onBoard()) {
                // An issue offered off the board carries the version the board offers it at,
                // which the planner judged before the save; its expectations guard the rest.
                continue;
            }
            final Version judged = basis.of(id);
            final String held = TrackerBoardReader.shown(seen.issue(id).version());
            if (judged != null
                    && !judged.value().equals(held)
                    && !seen.confirmedAs(ref, judged.value())) {
                LOG.debug(
                        "The write on {} is stale before it is sent: judged on version {}, the issue"
                                + " held for its expectations stands at {}",
                        id,
                        judged.value(),
                        held);
                return true;
            }
        }
        return false;
    }

    /** Whether a part may be guarded: the board's order may not. */
    static boolean guardable(final Part part) {
        return part != Part.Own.RANK && !RANK_FIELD.equals(part);
    }

    /**
     * Adds a part to what is guarded of an issue.
     *
     * @param parts the parts so far, by issue
     * @param ref the issue
     * @param part the part, ignored when it is the board's order; {@link #WHOLE} for the whole
     *     issue
     */
    static void add(final Map<IssueRef, Set<Part>> parts, final IssueRef ref, final Part part) {
        if (guardable(part)) {
            parts.computeIfAbsent(ref, r -> new LinkedHashSet<>()).add(part);
        }
    }

    /**
     * Whether two commands' parts meet: one's guard names a part the other writes, or guards the
     * whole of an issue the other writes at all.
     *
     * @param guard what one command guards
     * @param written what the other command writes
     * @return true when they share an issue and a part of it
     */
    static boolean meet(
            final Map<IssueRef, Set<Part>> guard, final Map<IssueRef, Set<Part>> written) {
        for (final Map.Entry<IssueRef, Set<Part>> entry : written.entrySet()) {
            final Set<Part> guarded = guard.get(entry.getKey());
            if (guarded != null
                    && (guarded.contains(WHOLE)
                            || entry.getValue().stream().anyMatch(guarded::contains))) {
                return true;
            }
        }
        return false;
    }
}
