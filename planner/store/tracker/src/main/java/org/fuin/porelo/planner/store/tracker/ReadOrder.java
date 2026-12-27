package org.fuin.porelo.planner.store.tracker;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.fuin.porelo.issues.api.model.Issue;
import org.jspecify.annotations.Nullable;

/**
 * The order in which the board's reads and the planner's saves began, so an answer never lays an
 * older form of an item over a newer one the board holds.
 *
 * <p>Each read and each save's answer takes a mark from {@link #begin()}: a read before it asks the
 * tracker, a save once the tracker answered its execute, by which time the tracker's cache holds
 * what the save wrote. An item a read by id or a save's answer laid keeps that mark until a whole
 * answer begun after it is held: a read begun before leaves the item as it is, and a whole answer
 * begun before has it laid back over. A whole answer begun before the newest one held is not laid
 * at all, and neither is a read by id. Nothing in this order judges an item's version: the
 * tracker's cache answers each save of the planner's in its next read, and only the store checks a
 * save's answer against the versions the board showed when the save began.
 */
final class ReadOrder {

    /**
     * An item a read by id or a save's answer laid.
     *
     * @param began when that read or answer began, as {@link #begin()} counts
     * @param item the item as laid, or null when it went off the board
     * @param named the issue as the tracker answered it, or null when the read gave none
     */
    private record Laid(long began, BoardModel.@Nullable ProjectItem item, @Nullable Issue named) {}

    /** The items laid since the newest whole answer held, by their issues' node ids. */
    private final Map<String, Laid> laid = new LinkedHashMap<>();

    /**
     * Whether a parent off the board is archived, as read by its name.
     *
     * @param began when the read that told it began
     * @param archived whether it is archived
     */
    private record Above(long began, boolean archived) {}

    /** The parents off the board read since the newest whole answer held, by their node ids. */
    private final Map<String, Above> above = new LinkedHashMap<>();

    /** Counts the reads and answers begun. */
    private long ticks;

    /** When the newest whole answer held began, as {@link #begin()} counts. */
    private long whole;

    /**
     * Marks a read, or a save's answer, as begun.
     *
     * @return its place among those begun
     */
    synchronized long begin() {
        return ++ticks;
    }

    /**
     * Takes a whole answer as the newest unless one begun after it was taken already: whole answers
     * beside each other may end in any order, and an older one would hide a newer one.
     *
     * @param began when the whole answer began, from {@link #begin()}
     * @return whether it is the newest taken, and now counts as such
     */
    synchronized boolean takesWhole(final long began) {
        if (began < whole) {
            return false;
        }
        whole = began;
        return true;
    }

    /**
     * Lays a read by id or a save's answer onto a board and notes what it laid, in one step: an
     * item a read or answer begun later laid already keeps the board's form, and nothing is laid
     * once a whole answer begun later is held.
     *
     * @param base the board to lay it onto
     * @param delta what was read or answered, no whole answer
     * @param began when the read or answer began, from {@link #begin()}
     * @param apply lays a delta onto a board
     * @return the board with it
     */
    synchronized Snapshot lay(
            final Snapshot base,
            final Reread delta,
            final long began,
            final BiFunction<Snapshot, Reread, Snapshot> apply) {
        if (began < whole) {
            // A whole answer begun after this one is held and shows all this one could.
            return base;
        }
        final Set<String> newer = new LinkedHashSet<>();
        laid.forEach(
                (issue, each) -> {
                    if (each.began() > began) {
                        newer.add(issue);
                    }
                });
        final Set<String> newerAbove = new LinkedHashSet<>();
        above.forEach(
                (parent, each) -> {
                    if (each.began() > began) {
                        newerAbove.add(parent);
                    }
                });
        final Reread kept = delta.without(newer, newerAbove);
        final Snapshot fresh = apply.apply(base, kept);
        noted(kept, began);
        return fresh;
    }

    /**
     * Notes what a read by id laid onto a whole answer before that answer is held, as a whole
     * read's rounds are.
     *
     * @param delta what was read
     * @param began when the read began, from {@link #begin()}
     */
    synchronized void noted(final Reread delta, final long began) {
        final Map<String, Issue> named = delta.named();
        final Set<String> issues = new LinkedHashSet<>(delta.issues());
        delta.put()
                .values()
                .forEach(
                        item -> {
                            final BoardModel.BoardIssue issue = item.issue();
                            if (issue != null) {
                                issues.remove(issue.id());
                                note(issue.id(), new Laid(began, item, named(named, issue.id())));
                            }
                        });
        // Read and not put: off the board.
        issues.forEach(issue -> note(issue, new Laid(began, null, named(named, issue))));
        delta.parents()
                .read()
                .forEach(
                        (parent, archived) ->
                                above.merge(
                                        parent,
                                        new Above(began, archived),
                                        (had, now) -> had.began() < now.began() ? now : had));
    }

    private void note(final String issue, final Laid now) {
        final Laid had = laid.get(issue);
        if (had == null || had.began() < now.began()) {
            laid.put(issue, now);
        }
    }

    private static @Nullable Issue named(
            final @Nullable Map<String, Issue> named, final String issue) {
        return named == null ? null : named.get(issue);
    }

    /**
     * Answers what to lay over a whole answer: each item a read or answer begun after it laid, as
     * laid. The items laid before it are forgotten, since the whole answer shows them as they are
     * now.
     *
     * @param board the board the whole answer gives
     * @param began when the whole answer began, from {@link #begin()}
     * @return what to lay onto the board, or null when it holds every item as laid
     */
    synchronized @Nullable Reread over(final Snapshot board, final long began) {
        laid.values().removeIf(each -> each.began() < began);
        above.values().removeIf(each -> each.began() < began);
        final Map<String, BoardModel.ProjectItem> put = new LinkedHashMap<>();
        final Map<String, Boolean> archived = new LinkedHashMap<>();
        final Map<String, Issue> named = new LinkedHashMap<>();
        boolean differs = false;
        boolean unnamed = false;
        for (final Map.Entry<String, Laid> each : laid.entrySet()) {
            final String issue = each.getKey();
            final BoardModel.ProjectItem item = each.getValue().item();
            final Issue tracked = each.getValue().named();
            if (tracked != null) {
                named.put(issue, tracked);
            } else if (item != null) {
                unnamed = true;
            }
            if (item == null) {
                differs |= board.raw().values().stream().anyMatch(on -> of(on, issue));
            } else {
                put.put(item.id(), item);
                // The archived flag as laid: the whole answer's own would put it back.
                archived.put(item.id(), item.archived());
                differs |= !item.equals(board.raw().get(item.id()));
            }
        }
        final Map<String, Boolean> parents = new LinkedHashMap<>();
        for (final Map.Entry<String, Above> each : above.entrySet()) {
            final boolean told = each.getValue().archived();
            parents.put(each.getKey(), told);
            differs |= board.parents().getOrDefault(each.getKey(), told) != told;
        }
        if (!differs) {
            return null;
        }
        // The issues laid become what a save's expectations come from, as the board shows them.
        return new Reread(
                board.config(),
                null,
                put,
                laid.keySet(),
                archived,
                Map.of(),
                new Reread.Parents(parents, Map.of()),
                unnamed ? null : named);
    }

    private static boolean of(final BoardModel.ProjectItem item, final String issue) {
        final BoardModel.BoardIssue its = item.issue();
        return its != null && issue.equals(its.id());
    }

    /** Forgets every item laid, as the board is dropped and read anew from the tracker. */
    synchronized void clear() {
        laid.clear();
        above.clear();
    }

    /** How many items laid are held over the next whole answer. */
    synchronized int size() {
        return laid.size();
    }
}
