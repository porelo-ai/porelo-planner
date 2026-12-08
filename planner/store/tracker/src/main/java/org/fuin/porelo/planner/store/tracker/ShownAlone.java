package org.fuin.porelo.planner.store.tracker;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;

/**
 * The versions the read after a write gave of its targets that show the write alone: the target as
 * read after it differs from the target as the write was checked on it right before only where the
 * write wrote. Any other version may carry another writer's change made between the two, so a later
 * command of the group is never put on it. Bounded as {@link JudgedViews} is; an item dropped is
 * not confirmed, and nothing survives a restart.
 */
final class ShownAlone {

    /** The most items kept; the least recently judged goes first. */
    static final int MOST = 1024;

    /**
     * A target of a write: the item as the write was checked on it right before it, the places the
     * write wrote, and the issue a create made under it.
     *
     * @param id the item's id
     * @param before the item as the write was checked on it
     * @param written the places the write wrote
     * @param gained the id of the issue a create made as its sub-issue, which its list gains and
     *     nothing else of it, or null
     */
    record Target(String id, ItemView before, Set<Place> written, @Nullable String gained) {

        /** Copies the places. */
        Target {
            written = Set.copyOf(written);
        }

        /**
         * A target that gains no sub-issue.
         *
         * @param id the item's id
         * @param before the item as the write was checked on it
         * @param written the places the write wrote
         */
        Target(final String id, final ItemView before, final Set<Place> written) {
            this(id, before, written, null);
        }
    }

    /** The version the latest read after a write confirmed, by item id. */
    private final Map<String, Version> confirmed =
            new LinkedHashMap<>(16, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(final Map.Entry<String, Version> eldest) {
                    return size() > MOST;
                }
            };

    /**
     * Forgets what earlier writes confirmed of the items given, before a write's read after it
     * judges them anew.
     *
     * @param ids the items' ids
     */
    synchronized void forget(final Set<String> ids) {
        confirmed.keySet().removeAll(ids);
    }

    /**
     * Keeps the version the read after a write gave of its target when it shows the write alone.
     *
     * @param target the target as the write was checked on it
     * @param after the target as read after the write
     * @param made the issue the target gained as that read gave it, or null
     * @param story whether the target is a story
     */
    synchronized void judge(
            final Target target,
            final ItemView after,
            final @Nullable ItemView made,
            final boolean story) {
        if (alone(target, after, made, story)) {
            confirmed.put(target.id(), ItemVersions.of(after));
        } else {
            confirmed.remove(target.id());
        }
    }

    /**
     * Whether a version a write answered of its target shows that write alone.
     *
     * @param id the item's id
     * @param version the version answered
     * @return true only for the version the latest read after a write of it confirmed
     */
    synchronized boolean confirmed(final String id, final Version version) {
        return version.equals(confirmed.get(id));
    }

    /**
     * Whether the item as read after a write differs from it as the write was checked on it only
     * where the write wrote: every field, label, count and list compared but those places. An item
     * not shown whole by either read, past the page GitHub gave or in a body whose parts cannot be
     * told apart, never is. A target that gained an issue is compared with that issue left out of
     * its sub-issues after, so it never is when the read after does not list that issue.
     *
     * @param target the target as the write was checked on it
     * @param after the target as read after the write
     * @param made the issue the target gained as that read gave it, or null
     * @param story whether the target is a story
     * @return whether it shows the write alone
     */
    static boolean alone(
            final Target target,
            final ItemView after,
            final @Nullable ItemView made,
            final boolean story) {
        final Set<Place> written = target.written();
        if (blind(target.before(), written, story) || blind(after, written, story)) {
            return false;
        }
        final @Nullable String gained;
        if (target.gained() == null) {
            gained = null;
        } else if (made == null || !after.subIssueIds().contains(made.issueId())) {
            return false;
        } else {
            gained = made.issueId();
        }
        final @Nullable List<@Nullable Object> before = shown(target.before(), written, null);
        return before != null && before.equals(shown(after, written, gained));
    }

    /**
     * The places a fields write writes.
     *
     * @param fields the fields
     * @return the places
     */
    static Set<Place> of(final Fields fields) {
        final Set<Place> places = new LinkedHashSet<>();
        for (final Fields.Field field : fields.named()) {
            places.add(
                    switch (field) {
                        case SIZE -> Place.field(FieldNames.SIZE);
                        case ESTIMATE -> Place.field(FieldNames.ESTIMATE);
                        case PRIORITY -> Place.PRIORITY;
                        case RANK -> Place.field(FieldNames.RANK);
                    });
        }
        return places;
    }

    /**
     * The places a text edit writes: its title, each part it writes or removes, and each topic
     * label it sets or removes on the item as it was checked on it. Sections and loose paragraphs
     * it adds are named by no place, so an edit of them is never confirmed.
     *
     * @param edit the edit
     * @param before the item as the edit was checked on it
     * @return the places
     */
    static Set<Place> of(final TextEdit edit, final ItemView before) {
        final Set<Place> places = new LinkedHashSet<>();
        if (edit.title() != null) {
            places.add(Place.TITLE);
        }
        edit.written().keySet().forEach(part -> places.add(Place.body(part)));
        edit.removed().forEach(part -> places.add(Place.body(part)));
        final @Nullable List<String> labels = edit.labels();
        if (labels != null) {
            final List<String> carried = TopicLabels.topicOf(before.labels());
            TopicLabels.NAMES.stream()
                    .filter(name -> labels.contains(name) != carried.contains(name))
                    .forEach(name -> places.add(Place.label(name)));
        }
        return places;
    }

    /**
     * The places a window's save writes, by each item it writes: a state with its close, the worker
     * and the priority; a reason is a comment, which no item shows.
     *
     * @param writes the writes
     * @return the places by item id, every item the save writes named
     */
    static Map<String, Set<Place>> of(final Writes writes) {
        final Map<String, Set<Place>> places = new LinkedHashMap<>();
        writes.issues().keySet().forEach(id -> add(places, id, Place.STATE));
        writes.stories().keySet().forEach(id -> add(places, id, Place.STATE));
        writes.workers().keySet().forEach(id -> add(places, id, Place.WORKER));
        writes.priorities().keySet().forEach(id -> add(places, id, Place.PRIORITY));
        writes.issueReasons().keySet().forEach(id -> places.putIfAbsent(id, new LinkedHashSet<>()));
        writes.storyReasons().keySet().forEach(id -> places.putIfAbsent(id, new LinkedHashSet<>()));
        return places;
    }

    private static void add(final Map<String, Set<Place>> places, final String id, final Place at) {
        places.computeIfAbsent(id, key -> new LinkedHashSet<>()).add(at);
    }

    /**
     * Whether the item does not show whole what the comparison reads: its values, its labels, its
     * blockers, its sub-issues, or a body part the write wrote.
     */
    private static boolean blind(
            final ItemView item, final Set<Place> written, final boolean story) {
        for (final Place place :
                List.of(
                        Place.WORKER,
                        Place.label(TopicLabels.NAMES.getFirst()),
                        Place.BLOCKERS,
                        Place.SUB_ISSUES)) {
            if (CommandMerge.blind(place, story, item)) {
                return true;
            }
        }
        return written.stream()
                .anyMatch(
                        place ->
                                place.kind() == Place.Kind.BODY
                                        && CommandMerge.blind(place, story, item));
    }

    /**
     * Everything the item's version covers, each place the write wrote and the sub-issue it gained
     * left out; null when the body cannot be told without a part the write wrote.
     */
    private static @Nullable List<@Nullable Object> shown(
            final ItemView item, final Set<Place> written, final @Nullable String gained) {
        final Map<String, String> fields = new TreeMap<>(item.fields());
        final Set<String> topics = new LinkedHashSet<>();
        for (final Place place : written) {
            switch (place.kind()) {
                case STATE -> fields.remove(FieldNames.STATUS);
                case WORKER -> fields.remove(FieldNames.WORKER);
                case PRIORITY -> fields.remove(FieldNames.PRIORITY);
                case FIELD -> fields.remove(Objects.requireNonNull(place.name()));
                case LABEL -> topics.add(Objects.requireNonNull(place.name()));
                default -> {
                    // Compared or left out below.
                }
            }
        }
        final @Nullable String body = body(item.body(), written);
        if (body == null) {
            return null;
        }
        return Arrays.<@Nullable Object>asList(
                item.itemId(),
                item.issueId(),
                item.repository(),
                item.number(),
                item.issueType(),
                item.archived(),
                fields,
                item.partial(),
                item.unseenValues(),
                item.unseenLabels(),
                item.labels().stream()
                        .filter(
                                label ->
                                        TopicLabels.topicOf(List.of(label)).stream()
                                                .noneMatch(topics::contains))
                        .sorted()
                        .toList(),
                written.contains(Place.STATE)
                        ? null
                        : Arrays.asList(item.open(), item.stateReason()),
                written.contains(Place.PARENT) ? null : item.parentIssueId(),
                written.contains(Place.SUB_ISSUES)
                        ? null
                        : Arrays.asList(
                                item.subIssueIds().stream()
                                        .filter(child -> !child.equals(gained))
                                        .toList(),
                                item.subIssueCount() - (gained == null ? 0 : 1)),
                written.contains(Place.BLOCKERS)
                        ? null
                        : Arrays.asList(
                                item.blockedByIds().stream().sorted().toList(),
                                item.unseenBlockers(),
                                item.blockerCount()),
                written.contains(Place.TITLE) ? null : item.title(),
                body);
    }

    /**
     * The body without the parts the write wrote, "" when it wrote the body whole, or null when its
     * parts cannot be told apart.
     */
    private static @Nullable String body(final String body, final Set<Place> written) {
        if (written.contains(Place.WHOLE_BODY)) {
            return "";
        }
        final List<String> parts =
                written.stream()
                        .filter(place -> place.kind() == Place.Kind.BODY)
                        .map(place -> Objects.requireNonNull(place.name()))
                        .toList();
        if (parts.isEmpty()) {
            return body;
        }
        try {
            BodySections sections = BodySections.read(body);
            for (final String part : parts) {
                sections = sections.without(BodySections.Part.of(TextEdit.Part.valueOf(part)));
            }
            return sections.text();
        } catch (final IllegalArgumentException unclear) {
            return null;
        }
    }
}
