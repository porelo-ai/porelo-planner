package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.cache.OverlaidItem;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The items the board holds over GitHub's last whole list: each item the planner saved or read by
 * id since, as that read gave it, with the versions GitHub's lists may still show of it.
 *
 * <p>GitHub's lists show a change only a moment after a read by id does. So a read by id is
 * current: it updates its item's entry and never releases one. Only a whole read's list releases,
 * by the item's version alone, never by times or the look's pages:
 *
 * <ul>
 *   <li>the list shows a version the entry keeps as earlier: the list lags, and the entry stays;
 *   <li>the list shows the version read by id: the list caught up, and the entry leaves;
 *   <li>the list shows any other version: someone changed the item since, and the list wins.
 * </ul>
 *
 * <p>An item the list does not carry, or that GitHub says is gone, has the version {@link #ABSENT},
 * so an item just made stays while the list lacks it, and one gone stays gone.
 *
 * <p>A read by id begun before the list that released its item is older than that list, so it
 * neither takes the item up again nor lays its answer over the list's.
 *
 * <p>A read by id can lag too, as a replica of the tracker answers a moment after a write: it lags
 * when it shows its item changed earlier than the item the board holds, or, changed at the same
 * time, at a version the entry passed already, until reads begun after the entry have shown that
 * version twice, or a whole list begun after it once, as a person's change of a board field does.
 * It is kept out, so an item's version never goes back and a write sent with the newer one is not
 * refused as changed. A change at the tracker after the one held is laid whatever version it shows,
 * so a revert is never hidden, and a save's own answer tells the item as that save left it. The
 * versions are the ones the board shows, the tracker's own, so an edit no field of the board holds
 * moves them too; an entry's earlier versions stay until a whole list releases it.
 */
final class OwnSaves {

    private static final Logger LOG = LoggerFactory.getLogger(OwnSaves.class);

    /** The version of an item a read does not carry, or GitHub says is gone from the board. */
    static final Version ABSENT = new Version("absent");

    /**
     * One item held over the list.
     *
     * @param item the item as last read by id; when gone, as last seen, which names its issue
     * @param gone whether the last read by id found the item no longer on the board
     * @param version its version as last read by id, {@link #ABSENT} when gone
     * @param earlier the versions a list may still show of it, none of them its version
     * @param read when the read by id that gave it began, as {@link #begin()} counts
     * @param tracked the issue as the tracker answered it with the item, which a save's
     *     expectations are taken from while the entry is laid over a list; null when the read gave
     *     none, as a whole read's round or a copy
     */
    private record Entry(
            BoardModel.ProjectItem item,
            boolean gone,
            Version version,
            Set<Version> earlier,
            long read,
            @Nullable Issue tracked) {}

    /**
     * An earlier version of an item that reads begun after its entry showed at the time the entry
     * holds, as a person's change of a board field that leaves the issue's time shows.
     *
     * @param version the version shown
     * @param reads how many reads by id begun after the entry showed it in a row
     */
    private record Repeat(Version version, int reads) {}

    /** Reads by id begun after an entry that must show one earlier version before it is laid. */
    private static final int REPEATS = 2;

    /**
     * An item a whole list released.
     *
     * @param issue its issue's node id, or null when it names none
     * @param listed when the read of that list began, as {@link #begin()} counts
     */
    private record Released(@Nullable String issue, long listed) {}

    private final Map<String, Entry> entries = new LinkedHashMap<>();

    /** The items whole lists released, kept while the board lists them or one read after. */
    private final Map<String, Released> released = new HashMap<>();

    /** Counts the reads by id begun, so an older read never replaces a newer one's answer. */
    private long ticks;

    /** When the newest whole read taken began, as {@link #begin()} counts. */
    private long wholeRead;

    /** The earlier version reads begun after each entry showed at its time, by the items' ids. */
    private final Map<String, Repeat> repeats = new HashMap<>();

    /** The version each item was last told lagging at, so one stuck item is told once. */
    private final Map<String, Version> told = new HashMap<>();

    /**
     * Marks a read by id as begun, before GitHub is asked.
     *
     * @return the read's place among the reads begun
     */
    synchronized long begin() {
        return ++ticks;
    }

    /**
     * Takes a whole read as the newest unless one begun after it was taken already: reads beside
     * each other may end in any order, and an older one would hide what the newer one shows.
     *
     * @param began when the whole read began, from {@link #begin()}
     * @return whether the read is the newest taken, and now counts as such
     */
    synchronized boolean takesWhole(final long began) {
        if (began < wholeRead) {
            return false;
        }
        wholeRead = began;
        return true;
    }

    /**
     * Takes what a read by id found: each item whose version moved becomes its entry's newest form,
     * the version it replaces kept as one a list may still show; an item whose version did not move
     * holds nothing. An item a read begun later answered already is left alone; one a list read
     * after this read began released, {@link #readSince(long)} names, so the read leaves it out.
     *
     * @param before the board the read was laid onto
     * @param after the board with the read laid on
     * @param itemIds the items read, those GitHub no longer holds on the board among them
     * @param began when the read began, from {@link #begin()}
     */
    synchronized void readById(
            final Snapshot before,
            final Snapshot after,
            final Collection<String> itemIds,
            final long began) {
        readById(before, after, itemIds, began, false, null);
    }

    private void readById(
            final Snapshot before,
            final Snapshot after,
            final Collection<String> itemIds,
            final long began,
            final boolean own,
            final @Nullable Map<String, Issue> named) {
        for (final String id : itemIds) {
            final Entry entry = entries.get(id);
            if (entry != null && entry.read() > began) {
                // A read begun after this one answered the item already.
                continue;
            }
            final BoardModel.ProjectItem now = after.raw().get(id);
            final BoardModel.ProjectItem was = before.raw().get(id);
            if (!own && entry != null && now != null && lags(now, entry.item(), entry, after)) {
                // A whole read's round that lags: the entry is laid back over it.
                continue;
            }
            final Version is = version(now, after);
            final Version had = entry != null ? entry.version() : version(was, before);
            if (is.equals(had)) {
                continue;
            }
            final BoardModel.ProjectItem shown =
                    now != null ? now : entry != null ? entry.item() : was;
            if (shown == null || shown.issue() == null) {
                // No planning item: nothing to lay over a list or to name.
                continue;
            }
            final Set<Version> earlier =
                    new LinkedHashSet<>(entry == null ? Set.of() : entry.earlier());
            earlier.add(had);
            earlier.remove(is);
            final BoardModel.BoardIssue issue = shown.issue();
            final Issue tracked = named == null ? null : named.get(issue.id());
            entries.put(id, new Entry(shown, now == null, is, earlier, began, tracked));
            repeats.remove(id);
            released.remove(id);
        }
    }

    /**
     * Lays a read by id onto a board and takes it into the entries, in one step, so two reads of
     * one item that end close together are judged one after the other: an item a read begun later
     * answered already, or a list read after it began released, keeps the board's form, and so does
     * one the read answers lagging.
     *
     * @param base the board to lay it onto
     * @param delta what was read, no whole read
     * @param began when the read began, from {@link #begin()}
     * @param own whether it is the answer of a save of the planner's own, which tells the items as
     *     that save left them unless a read begun after the save answered them already
     * @param apply lays a delta onto a board
     * @return the board with it
     */
    synchronized Snapshot lay(
            final Snapshot base,
            final Reread delta,
            final long began,
            final boolean own,
            final BiFunction<Snapshot, Reread, Snapshot> apply) {
        final Set<String> left = new LinkedHashSet<>(readSince(began));
        if (!own) {
            left.addAll(lagging(base, delta, began));
        }
        final Reread kept = delta.without(left);
        final Snapshot fresh = apply.apply(base, kept);
        readById(base, fresh, kept.items(base), began, own, kept.named());
        return fresh;
    }

    /**
     * The issues' node ids of the items a read answers lagging: changed earlier than the item the
     * entry or, without one, the board holds; or changed at the same time at a version the entry
     * passed, until {@link #REPEATS} reads begun after the entry have shown that same version, as a
     * person's change of a board field shows, which leaves the issue's time as it was.
     */
    private Set<String> lagging(final Snapshot base, final Reread delta, final long began) {
        final Set<String> issues = new LinkedHashSet<>();
        delta.put()
                .forEach(
                        (id, read) -> {
                            final BoardModel.BoardIssue issue = read.issue();
                            final Entry entry = entries.get(id);
                            final BoardModel.ProjectItem held =
                                    entry != null ? entry.item() : base.raw().get(id);
                            if (issue == null
                                    || held == null
                                    || !lags(read, held, entry, base)
                                    || shownAgain(id, read, held, entry, base, began)) {
                                told.remove(id);
                                return;
                            }
                            issues.add(issue.id());
                            final Version shown = version(read, base);
                            if (!shown.equals(told.put(id, shown))) {
                                LOG.info(
                                        "A read by id answered the item {} of issue {} older than"
                                                + " the board holds it; the board keeps its own",
                                        id,
                                        issue.id());
                            }
                        });
        return issues;
    }

    /**
     * Whether an item read by id lags behind the one held: changed earlier, or changed at the same
     * time at a version the entry passed, or shown again after the entry found it gone.
     *
     * @param read the item as the read gave it
     * @param held the item as the entry or the board holds it
     * @param entry the item's entry, or null when it has none
     * @param board the board the read is laid onto, which names the fields
     */
    private static boolean lags(
            final BoardModel.ProjectItem read,
            final BoardModel.ProjectItem held,
            final @Nullable Entry entry,
            final Snapshot board) {
        final BoardModel.BoardIssue was = held.issue();
        final BoardModel.BoardIssue is = read.issue();
        if (was == null || is == null) {
            return false;
        }
        if (is.updatedAt().isBefore(was.updatedAt())) {
            return true;
        }
        return is.updatedAt().equals(was.updatedAt())
                && entry != null
                && entry.earlier().contains(version(read, board));
    }

    /**
     * Whether an item read at the time its entry holds, at a version the entry passed, has been
     * shown so by enough reads begun after the entry to be laid: each such read is counted, and the
     * count starts again at another version.
     */
    private boolean shownAgain(
            final String id,
            final BoardModel.ProjectItem read,
            final BoardModel.ProjectItem held,
            final @Nullable Entry entry,
            final Snapshot board,
            final long began) {
        if (entry == null || began <= entry.read() || !sameTime(read, held)) {
            return false;
        }
        final Version shown = version(read, board);
        final Repeat had = repeats.get(id);
        final int reads = had != null && had.version().equals(shown) ? had.reads() + 1 : 1;
        if (reads < REPEATS) {
            repeats.put(id, new Repeat(shown, reads));
            return false;
        }
        repeats.remove(id);
        return true;
    }

    /** Whether two items' issues changed last at the same time. */
    private static boolean sameTime(
            final BoardModel.ProjectItem one, final BoardModel.ProjectItem two) {
        final BoardModel.BoardIssue first = one.issue();
        final BoardModel.BoardIssue second = two.issue();
        return first != null && second != null && first.updatedAt().equals(second.updatedAt());
    }

    /**
     * Answers the issues' node ids of the entries a read begun after the one given answered, and of
     * the items a list read after it began released, whose form that read must leave alone.
     *
     * @param began when the read began, from {@link #begin()}
     * @return the issues' node ids
     */
    synchronized Set<String> readSince(final long began) {
        final Set<String> issues = new LinkedHashSet<>();
        for (final Entry entry : entries.values()) {
            final BoardModel.BoardIssue issue = entry.item().issue();
            if (entry.read() > began && issue != null) {
                issues.add(issue.id());
            }
        }
        for (final Released let : released.values()) {
            if (let.listed() > began && let.issue() != null) {
                issues.add(let.issue());
            }
        }
        return issues;
    }

    /**
     * Takes a whole read's list: releases each entry whose item the list shows at any version but
     * one it may still show while it lags. An empty list is taken as any other: the project holds
     * no items yet, or none the list shows yet. An item a save in flight has written stays: that
     * save's read after its write is newer than any list, and lands on the entry.
     *
     * @param list the board as GitHub's whole list gave it, before any read by id was laid on
     * @param began when the read of the list began, from {@link #begin()}
     * @param inFlight what the saves still in flight have written so far
     */
    synchronized void listed(final Snapshot list, final long began, final Touched.Ids inFlight) {
        final Set<String> now = new HashSet<>();
        final Iterator<Map.Entry<String, Entry>> each = entries.entrySet().iterator();
        while (each.hasNext()) {
            final Map.Entry<String, Entry> held = each.next();
            final Entry entry = held.getValue();
            if (lagsAsListed(list.raw().get(held.getKey()), entry, list, began)
                    || matches(entry.item(), inFlight)) {
                continue;
            }
            final BoardModel.BoardIssue issue = entry.item().issue();
            repeats.remove(held.getKey());
            released.put(held.getKey(), new Released(issue == null ? null : issue.id(), began));
            now.add(held.getKey());
            each.remove();
        }
        // Bounded by the board: an item off the list keeps its mark for this one read only.
        released.keySet().removeIf(id -> !now.contains(id) && !list.raw().containsKey(id));
    }

    /**
     * Whether a whole list shows an entry's item lagging: changed earlier than the entry holds it,
     * or at a version the entry passed, but for one shown at the entry's own time by a list begun
     * after the entry, which a person's change of a board field leaves so.
     */
    private static boolean lagsAsListed(
            final BoardModel.@Nullable ProjectItem listed,
            final Entry entry,
            final Snapshot list,
            final long began) {
        final Version shown = version(listed, list);
        if (listed != null) {
            final BoardModel.BoardIssue is = listed.issue();
            final BoardModel.BoardIssue was = entry.item().issue();
            if (is != null && was != null && is.updatedAt().isBefore(was.updatedAt())) {
                return true;
            }
        }
        if (!entry.earlier().contains(shown)) {
            return false;
        }
        return listed == null
                || ABSENT.equals(shown)
                || began <= entry.read()
                || !sameTime(listed, entry.item());
    }

    /**
     * The issues as the tracker answered them with the items the entries hold over a list, by their
     * node ids, so a save's expectations are taken from the version the board shows.
     *
     * @return the issues, of the entries that carry one and are not gone
     */
    synchronized Map<String, Issue> heldIssues() {
        final Map<String, Issue> issues = new LinkedHashMap<>();
        for (final Entry entry : entries.values()) {
            final Issue tracked = entry.tracked();
            if (!entry.gone() && tracked != null) {
                issues.put(tracked.ref().value(), tracked);
            }
        }
        return issues;
    }

    /**
     * Answers what the entries lay over a board: each item in its form read by id, and each one
     * gone taken off.
     *
     * @param board the board
     * @return what to lay onto the board, or null when it holds every entry as it is
     */
    synchronized @Nullable Reread over(final Snapshot board) {
        final Map<String, BoardModel.ProjectItem> put = new LinkedHashMap<>();
        final Set<String> issues = new LinkedHashSet<>();
        final Map<String, Boolean> archived = new LinkedHashMap<>();
        boolean differs = false;
        for (final Map.Entry<String, Entry> each : entries.entrySet()) {
            final Entry entry = each.getValue();
            final BoardModel.BoardIssue issue = entry.item().issue();
            if (issue == null) {
                continue;
            }
            issues.add(issue.id());
            if (entry.gone()) {
                differs |=
                        board.raw().values().stream()
                                .anyMatch(
                                        item -> {
                                            final BoardModel.BoardIssue other = item.issue();
                                            return other != null && issue.id().equals(other.id());
                                        });
            } else {
                put.put(each.getKey(), entry.item());
                // The archived flag as read: a whole list lagging it would otherwise put it back.
                archived.put(each.getKey(), entry.item().archived());
                differs |= !entry.item().equals(board.raw().get(each.getKey()));
            }
        }
        return differs ? new Reread(board.config(), put, issues, archived, Map.of()) : null;
    }

    /** Drops every entry, as the board is dropped and read anew from the tracker. */
    synchronized void clear() {
        entries.clear();
        released.clear();
        repeats.clear();
        told.clear();
    }

    /** How many entries are held. */
    synchronized int size() {
        return entries.size();
    }

    /**
     * Takes the entries a board's copy kept, so a start keeps an item the list still lags; an entry
     * that cannot be taken refuses them all and leaves those held as they were.
     *
     * @param items the copy's entries
     */
    synchronized void load(final List<OverlaidItem> items) {
        final Map<String, Entry> loaded = new LinkedHashMap<>();
        for (final OverlaidItem item : items) {
            final Set<Version> earlier = new LinkedHashSet<>();
            item.earlier().forEach(value -> earlier.add(new Version(value)));
            final BoardModel.ProjectItem held = BoardCopyMapping.item(item.item());
            final Version version = new Version(item.version());
            if (!keyedAsShown(held, item.gone(), version, earlier)) {
                // Kept by a planner that keyed its entries otherwise: the whole list after the
                // start reads the item anew.
                continue;
            }
            loaded.put(item.id(), new Entry(held, item.gone(), version, earlier, 0L, null));
        }
        clear();
        entries.putAll(loaded);
    }

    /**
     * Whether a copy's entry is keyed on the version its item shows: one held is at its item's
     * shown version, one gone or left out of the board keeps it among its earlier ones; an item
     * that shows none is keyed otherwise in every form and is taken.
     */
    private static boolean keyedAsShown(
            final BoardModel.ProjectItem item,
            final boolean gone,
            final Version version,
            final Set<Version> earlier) {
        final String shown = item.version();
        if (shown == null) {
            return true;
        }
        final Version key = new Version(shown);
        return gone || ABSENT.equals(version) ? earlier.contains(key) : version.equals(key);
    }

    /**
     * Answers the entries as the board's copy keeps them.
     *
     * @return the entries, in the order they were first held
     */
    synchronized List<OverlaidItem> copied() {
        final List<OverlaidItem> copied = new ArrayList<>();
        entries.forEach(
                (id, entry) ->
                        copied.add(
                                new OverlaidItem(
                                        id,
                                        BoardCopyMapping.tracked(entry.item()),
                                        entry.gone(),
                                        entry.version().value(),
                                        entry.earlier().stream().map(Version::value).toList())));
        return copied;
    }

    /**
     * An item's version as the board shows it, so an item of a list and one read by id compare, and
     * the entries and the board compare one thing: the tracker's own version where the item carries
     * one, which also moves with an edit no field of the board holds; else one taken over the item
     * as the board maps it. An item the board leaves out, or none, is {@link #ABSENT}.
     *
     * @param item the item, or null when the read does not carry it
     * @param board the board it was read into, which names the fields
     * @return its version
     */
    static Version version(final BoardModel.@Nullable ProjectItem item, final Snapshot board) {
        if (item == null) {
            return ABSENT;
        }
        final ItemView view =
                BoardMapping.view(
                        item,
                        board.config(),
                        board.fieldNames(),
                        new ArrayList<>(),
                        new HashSet<>());
        if (view == null) {
            return ABSENT;
        }
        final String shown = item.version();
        return shown != null ? new Version(shown) : ItemVersions.of(view);
    }

    /** Whether a write touched an item, by any of the names GitHub's calls gave it. */
    private static boolean matches(final BoardModel.ProjectItem item, final Touched.Ids touched) {
        if (touched.items().contains(item.id())) {
            return true;
        }
        final BoardModel.BoardIssue issue = item.issue();
        if (issue == null) {
            return false;
        }
        final String name = issue.repository();
        final String repository = name.substring(name.indexOf('/') + 1).toLowerCase(Locale.ROOT);
        return touched.issues().contains(issue.id())
                || touched.numbered().contains(repository + "#" + issue.number())
                || touched.databaseIds().contains(issue.databaseId());
    }
}
