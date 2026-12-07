package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;

/**
 * What one call of several saves read of its items before them, and what its saves wrote that is
 * not read again yet. An item is read again for a save begun too long after its read, so what
 * somebody else changed meanwhile is seen; one the call wrote itself keeps the view read before, as
 * the call's later saves are judged on it, only while nothing but what the call wrote differs.
 */
final class CallReads {

    /**
     * The longest time a read judges a save begun after it: within it a field, worker or link
     * somebody else changes since is written over unseen.
     */
    static final Duration KEPT = Duration.ofSeconds(10);

    /** A project field, followed by its name. */
    static final String FIELD = "field ";

    static final String TITLE = "title";
    static final String BODY = "body";
    static final String LABELS = "labels";
    static final String PARENT = "parent";
    static final String SUB_ISSUES = "sub-issues";
    static final String BLOCKERS = "blockers";

    private final LongSupplier nanos;

    private final Map<String, Long> readAt = new HashMap<>();

    /** What the call wrote or is writing of each issue, by node id. */
    private final Map<String, Set<String>> own = new HashMap<>();

    private @Nullable Snapshot snapshot;

    private Touched.Ids wrote = new Touched.Ids(Set.of(), Set.of(), Set.of(), Set.of());

    /**
     * Holds nothing yet.
     *
     * @param nanos the monotonic clock the reads' age is told by
     */
    CallReads(final LongSupplier nanos) {
        this.nanos = nanos;
    }

    /**
     * Reads the issues this call did not read, or read longer ago than {@link #KEPT}.
     *
     * @param held the snapshot the store holds
     * @param nodes the issues' node ids
     * @param reread reads issues again onto a snapshot
     */
    void read(
            final Snapshot held,
            final Set<String> nodes,
            final BiFunction<Snapshot, Touched.Ids, Snapshot> reread) {
        final Set<String> due = new LinkedHashSet<>(nodes);
        due.removeIf(this::kept);
        fetched(held, due, reread);
    }

    /**
     * Answers issues as this call read them, reading those it did not read yet.
     *
     * @param base the snapshot the read is laid on
     * @param ids the issues
     * @param reread reads issues again onto a snapshot
     * @return the snapshot with them
     */
    Snapshot reread(
            final Snapshot base,
            final Touched.Ids ids,
            final BiFunction<Snapshot, Touched.Ids, Snapshot> reread) {
        if (!ids.items().isEmpty() || !ids.numbered().isEmpty() || !ids.databaseIds().isEmpty()) {
            return reread.apply(base, ids);
        }
        final Set<String> due = new LinkedHashSet<>(ids.issues());
        due.removeIf(this::kept);
        // The view of an issue the call wrote is left as it was read before.
        final Set<String> written = new LinkedHashSet<>(due);
        written.retainAll(own.keySet());
        written.retainAll(readAt.keySet());
        due.removeAll(written);
        fetched(base, due, reread);
        final Snapshot read = snapshot == null ? base : snapshot;
        return written.isEmpty()
                ? read
                : reread.apply(read, new Touched.Ids(written, Set.of(), Set.of(), Set.of()));
    }

    private void fetched(
            final Snapshot held,
            final Set<String> due,
            final BiFunction<Snapshot, Touched.Ids, Snapshot> reread) {
        if (due.isEmpty()) {
            return;
        }
        final long began = nanos.getAsLong();
        final Snapshot base = snapshot == null ? held : snapshot;
        final Snapshot read =
                reread.apply(base, new Touched.Ids(due, Set.of(), Set.of(), Set.of()));
        due.forEach(node -> readAt.put(node, began));
        snapshot = withOwnKept(base, read, due);
    }

    /**
     * The read with the view read before of each issue the call wrote that a reread of another, its
     * story or its issue, laid anew, where nothing but what the call wrote differs: the call's
     * later saves are judged on that view, not refused for the call's own write.
     */
    private Snapshot withOwnKept(
            final Snapshot before, final Snapshot read, final Set<String> due) {
        final Map<String, ItemView> items = new LinkedHashMap<>(read.items());
        boolean kept = false;
        for (final Map.Entry<String, ItemView> entry : before.items().entrySet()) {
            final ItemView old = entry.getValue();
            final Set<String> written = own.get(old.issueId());
            final ItemView now = items.get(entry.getKey());
            if (written != null
                    && !due.contains(old.issueId())
                    && readAt.containsKey(old.issueId())
                    && now != null
                    && !now.equals(old)
                    && parts(now, written).equals(parts(old, written))) {
                items.put(entry.getKey(), old);
                kept = true;
            }
        }
        return kept
                ? new Snapshot(
                        read.board(),
                        items,
                        read.config(),
                        read.raw(),
                        read.fieldFaults(),
                        read.fieldNames(),
                        read.restFieldIds(),
                        read.waits(),
                        read.unlisted())
                : read;
    }

    /**
     * The read a save is judged by: every item read but those whose version differs from the one
     * the save was judged on, which the save reads itself, so it is refused only for what stands
     * now, with what the call wrote of each before the save.
     *
     * @param held the snapshot the store holds
     * @param basis the versions the save was judged on
     * @param targets the items the save writes or that its writes change
     * @param reread reads issues again onto a snapshot
     * @return what the save need not read
     */
    BoardWriter.ReadBefore before(
            final Snapshot held,
            final Basis basis,
            final Set<String> targets,
            final BiFunction<Snapshot, Touched.Ids, Snapshot> reread) {
        final Snapshot read = snapshot;
        if (read == null) {
            return BoardWriter.ReadBefore.none(held);
        }
        renewOwn(read, targets, reread);
        final Set<String> nodes = new LinkedHashSet<>(readAt.keySet());
        nodes.removeIf(node -> !kept(node));
        read.items()
                .forEach(
                        (id, item) -> {
                            final Version judged = basis.of(id);
                            if (judged != null && !judged.equals(ItemVersions.of(item))) {
                                nodes.remove(item.issueId());
                            }
                        });
        // Copied now: what this save is about to write is noted after, and is no part of its own.
        final Map<String, Set<String>> written = new HashMap<>();
        nodes.forEach(
                node -> {
                    final Set<String> parts = own.get(node);
                    if (parts != null) {
                        written.put(node, Set.copyOf(parts));
                    }
                });
        return new BoardWriter.ReadBefore(read, nodes, written);
    }

    /** Whether an issue's read is young enough to judge a save. */
    private boolean kept(final String node) {
        final Long at = readAt.get(node);
        return at != null && nanos.getAsLong() - at <= KEPT.toNanos();
    }

    /**
     * Reads the issues again that the call wrote and whose read is too old, and keeps the view of
     * each in which nothing differs but what the call wrote; any other is left to the save's own
     * read, which refuses it as changed.
     */
    private void renewOwn(
            final Snapshot read,
            final Set<String> targets,
            final BiFunction<Snapshot, Touched.Ids, Snapshot> reread) {
        final Map<String, ItemView> old = new LinkedHashMap<>();
        targets.forEach(
                id -> {
                    final ItemView item = read.items().get(id);
                    if (item != null
                            && own.containsKey(item.issueId())
                            && readAt.containsKey(item.issueId())
                            && !kept(item.issueId())) {
                        old.put(id, item);
                    }
                });
        if (old.isEmpty()) {
            return;
        }
        final long began = nanos.getAsLong();
        final Set<String> nodes = new LinkedHashSet<>();
        old.values().forEach(item -> nodes.add(item.issueId()));
        final Snapshot live =
                reread.apply(read, new Touched.Ids(nodes, Set.of(), Set.of(), Set.of()));
        old.forEach(
                (id, item) -> {
                    final ItemView now = live.items().get(id);
                    if (now != null
                            && parts(now, own.get(item.issueId()))
                                    .equals(parts(item, own.get(item.issueId())))) {
                        readAt.put(item.issueId(), began);
                    }
                });
    }

    /** What a person may change of an item, without the parts left out. */
    private static Map<String, Object> parts(
            final ItemView item, final @Nullable Set<String> without) {
        final Map<String, Object> parts = new HashMap<>();
        item.fields().forEach((name, value) -> parts.put(FIELD + name, value));
        parts.put("item", item.itemId());
        parts.put(TITLE, item.title());
        parts.put(BODY, item.body());
        parts.put(LABELS, List.of(item.labels().stream().sorted().toList(), item.unseenLabels()));
        parts.put(PARENT, String.valueOf(item.parentIssueId()));
        parts.put(SUB_ISSUES, List.of(item.subIssueIds(), item.subIssueCount()));
        parts.put(
                BLOCKERS,
                List.of(
                        item.blockedByIds().stream().sorted().toList(),
                        item.unseenBlockers(),
                        item.blockerCount()));
        parts.put(
                "rest",
                List.of(
                        item.open(),
                        String.valueOf(item.stateReason()),
                        String.valueOf(item.issueType())));
        if (without != null) {
            parts.keySet().removeAll(without);
        }
        return parts;
    }

    /**
     * Notes what a save of the call writes of an item, before it is sent: one that fails may have
     * written it.
     *
     * @param held the snapshot the store holds
     * @param id the item's id
     * @param parts the parts, as the constants of this class name them
     */
    void writes(final Snapshot held, final String id, final String... parts) {
        final ItemView item = held.items().get(id);
        if (item != null) {
            own.computeIfAbsent(item.issueId(), node -> new LinkedHashSet<>())
                    .addAll(List.of(parts));
        }
    }

    /** Notes what a save of the call touched at GitHub. */
    void wrote(final Touched.Ids touched) {
        wrote = TrackerStore.joined(wrote, touched);
    }

    /** What the call's saves touched that was not read again since. */
    Touched.Ids unread() {
        return wrote;
    }

    /** Notes that everything written was read again. */
    void readAgain() {
        wrote = new Touched.Ids(Set.of(), Set.of(), Set.of(), Set.of());
    }
}
