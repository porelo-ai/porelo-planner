package org.fuin.porelo.planner.store;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * One list's elements by keys and each element's place, laid from the edits of a later list on the
 * index of the list before, so an index of a list with a few edits costs those edits and not the
 * list.
 *
 * <p>The index of a whole list is its base. A list edited from an indexed one is indexed by a step
 * over that index: the elements the edits put in with their places, those they took out, and the
 * keys any of them have, each with its elements again; every other key answers as the index below,
 * and every other element's place follows from the edits. Steps stand on steps; past a few of them,
 * the steps are pressed into one layer over the base, and past a share of the list's size in edits,
 * the list is indexed whole again. An element held twice in a list has no single place to lay, so a
 * list holding one is never laid on.
 *
 * <p>Elements are told apart by identity, as a board's items are placed. Every answer equals that
 * of the index of the whole list.
 *
 * @param <E> the elements' type
 */
abstract class ItemIndex<E> {

    /** The most steps standing on one another before they are pressed into one layer. */
    private static final int MOST_STEPS = 16;

    /** The fewest edits since the base after which a list is indexed whole again. */
    private static final int FEWEST_EDITS_AGAIN = 64;

    /**
     * Each key's elements, in the list's order; an element under a key as often as it gives it.
     *
     * @param <E> the elements' type
     */
    @FunctionalInterface
    interface Keys<E> {

        /**
         * The keys an element is found by under this kind of key, once for each time it is found.
         *
         * @param element the element
         * @return its keys
         */
        List<String> of(E element);
    }

    private final List<Keys<E>> keys;

    private ItemIndex(final List<Keys<E>> keys) {
        this.keys = keys;
    }

    /**
     * The index of a whole list.
     *
     * @param keys the kinds of key, each answered by its number
     * @param all the list
     * @param <E> the elements' type
     * @return the index
     */
    static <E> ItemIndex<E> whole(final List<Keys<E>> keys, final List<E> all) {
        return new Base<>(keys, all);
    }

    /**
     * Answers the elements under a key, in the list's order.
     *
     * @param kind the kind of key, by its number
     * @param key the key
     * @return its elements, none when no element gives it
     */
    abstract List<E> values(int kind, String key);

    /**
     * Answers an element's place in the list, by identity.
     *
     * @param element the element
     * @return its index, or null for an element the list does not hold
     */
    abstract @Nullable Integer place(E element);

    /** The base every layer stands on. */
    abstract Base<E> base();

    /** The steps standing on the base or on a pressed layer, this one among them. */
    abstract int steps();

    /** The edits laid since the base. */
    abstract int edits();

    /**
     * Adds the elements and the keys laid since the base: an element put in or taken out, and each
     * key such an element has.
     */
    abstract void laid(Set<E> elements, List<Set<String>> touched);

    /**
     * The index of a later list, laid from the edits that made it from this index's list.
     *
     * @param edits the edits, in turn
     * @return its index, or null when it is to be indexed whole
     */
    final @Nullable ItemIndex<E> laid(final List<ItemList.Edit<E>> edits) {
        final Base<E> base = base();
        if (!base.single
                || edits() + edits.size() > Math.max(FEWEST_EDITS_AGAIN, base.all.size() / 4)) {
            return null;
        }
        final Step<E> step = Step.of(this, edits);
        if (step == null) {
            return null;
        }
        return step.steps() > MOST_STEPS ? new Pressed<>(base, step) : step;
    }

    final List<Keys<E>> keys() {
        return keys;
    }

    /** A set of elements by identity. */
    static <T> Set<T> identities() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    /** One set of keys for each kind of key. */
    private static List<Set<String>> keySets(final int kinds) {
        final List<Set<String>> sets = new ArrayList<>(kinds);
        for (int kind = 0; kind < kinds; kind++) {
            sets.add(new java.util.HashSet<>());
        }
        return sets;
    }

    /**
     * Each touched key's elements as an index answers them, held for a layer; a key none of the
     * elements give is held as none.
     */
    private static <E> List<Map<String, List<E>>> held(
            final List<Set<String>> touched,
            final Function<Integer, Function<String, List<E>>> of) {
        final List<Map<String, List<E>>> maps = new ArrayList<>(touched.size());
        for (int kind = 0; kind < touched.size(); kind++) {
            final Map<String, List<E>> map = new HashMap<>();
            final Function<String, List<E>> values = of.apply(kind);
            for (final String key : touched.get(kind)) {
                map.put(key, values.apply(key));
            }
            maps.add(map);
        }
        return maps;
    }

    /** The index of a whole list. */
    static final class Base<E> extends ItemIndex<E> {

        private final List<E> all;

        private final List<Map<String, List<E>>> maps;

        private final Map<E, Integer> places = new IdentityHashMap<>();

        /** Whether no element stands twice in the list, so the list may be laid on. */
        private final boolean single;

        private Base(final List<Keys<E>> keys, final List<E> all) {
            super(keys);
            this.all = all;
            this.maps = new ArrayList<>(keys.size());
            for (int kind = 0; kind < keys.size(); kind++) {
                maps.add(new HashMap<>());
            }
            boolean once = true;
            int place = 0;
            for (final E element : all) {
                for (int kind = 0; kind < keys.size(); kind++) {
                    for (final String key : keys.get(kind).of(element)) {
                        maps.get(kind).computeIfAbsent(key, k -> new ArrayList<>(1)).add(element);
                    }
                }
                if (places.putIfAbsent(element, place++) != null) {
                    once = false;
                }
            }
            this.single = once;
        }

        @Override
        List<E> values(final int kind, final String key) {
            return maps.get(kind).getOrDefault(key, List.of());
        }

        @Override
        @Nullable Integer place(final E element) {
            return places.get(element);
        }

        @Override
        Base<E> base() {
            return this;
        }

        @Override
        int steps() {
            return 0;
        }

        @Override
        int edits() {
            return 0;
        }

        @Override
        void laid(final Set<E> elements, final List<Set<String>> touched) {
            // Nothing is laid on the base itself.
        }
    }

    /**
     * The edits of one later list over the index of the list before: the elements they put in, by
     * their places, those they took out, and the keys of either, each with its elements again.
     */
    static final class Step<E> extends ItemIndex<E> {

        private final ItemIndex<E> below;

        private final List<ItemList.Edit<E>> edits;

        private final Map<E, Integer> own;

        private final Set<E> gone;

        private final List<Map<String, List<E>>> maps;

        private Step(
                final ItemIndex<E> below,
                final List<ItemList.Edit<E>> edits,
                final Map<E, Integer> own,
                final Set<E> gone,
                final List<Set<String>> touched) {
            super(below.keys());
            this.below = below;
            this.edits = List.copyOf(edits);
            this.own = own;
            this.gone = gone;
            // Each touched key is answered from the index below, its changed elements set right.
            this.maps = held(touched, kind -> key -> again(kind, key));
        }

        /** The step of the edits over an index, or null when they cannot be laid on it. */
        static <E> @Nullable Step<E> of(
                final ItemIndex<E> below, final List<ItemList.Edit<E>> edits) {
            // The elements put in, followed to the places they stand in after every edit.
            final List<E> inElements = new ArrayList<>();
            final List<Integer> inPlaces = new ArrayList<>();
            final Set<E> out = identities();
            for (final ItemList.Edit<E> edit : edits) {
                final int at = edit.index();
                switch (edit.kind()) {
                    case SET -> {
                        dropAt(inElements, inPlaces, at);
                        out.add(Objects.requireNonNull(edit.out()));
                        inElements.add(Objects.requireNonNull(edit.in()));
                        inPlaces.add(at);
                    }
                    case INSERT -> {
                        for (int i = 0; i < inPlaces.size(); i++) {
                            if (inPlaces.get(i) >= at) {
                                inPlaces.set(i, inPlaces.get(i) + 1);
                            }
                        }
                        inElements.add(Objects.requireNonNull(edit.in()));
                        inPlaces.add(at);
                    }
                    case REMOVE -> {
                        dropAt(inElements, inPlaces, at);
                        out.add(Objects.requireNonNull(edit.out()));
                        for (int i = 0; i < inPlaces.size(); i++) {
                            if (inPlaces.get(i) > at) {
                                inPlaces.set(i, inPlaces.get(i) - 1);
                            }
                        }
                    }
                }
            }
            final Map<E, Integer> own = new IdentityHashMap<>();
            for (int i = 0; i < inElements.size(); i++) {
                final E element = inElements.get(i);
                // One element put in twice, or put in beside itself, has no single place.
                if (own.put(element, inPlaces.get(i)) != null
                        || (!out.contains(element) && below.place(element) != null)) {
                    return null;
                }
            }
            final Set<E> gone = identities();
            for (final E element : out) {
                if (!own.containsKey(element)) {
                    gone.add(element);
                }
            }
            final List<Set<String>> touched = keySets(below.keys().size());
            for (final E element : out) {
                touch(below.keys(), element, touched);
            }
            for (final E element : own.keySet()) {
                touch(below.keys(), element, touched);
            }
            return new Step<>(below, edits, own, gone, touched);
        }

        private static <E> void dropAt(
                final List<E> elements, final List<Integer> places, final int at) {
            final int found = places.indexOf(at);
            if (found >= 0) {
                elements.remove(found);
                places.remove(found);
            }
        }

        private static <E> void touch(
                final List<Keys<E>> keys, final E element, final List<Set<String>> touched) {
            for (int kind = 0; kind < keys.size(); kind++) {
                touched.get(kind).addAll(keys.get(kind).of(element));
            }
        }

        /** A touched key's elements: those below that stay, and those put in, in their order. */
        private List<E> again(final int kind, final String key) {
            final List<E> found = new ArrayList<>();
            for (final E element : below.values(kind, key)) {
                if (!gone.contains(element) && !own.containsKey(element)) {
                    found.add(element);
                }
            }
            for (final E element : own.keySet()) {
                for (final String given : keys().get(kind).of(element)) {
                    if (given.equals(key)) {
                        found.add(element);
                    }
                }
            }
            found.sort(Comparator.comparingInt(element -> Objects.requireNonNull(place(element))));
            return found.isEmpty() ? List.of() : Collections.unmodifiableList(found);
        }

        @Override
        List<E> values(final int kind, final String key) {
            final List<E> held = maps.get(kind).get(key);
            return held != null ? held : below.values(kind, key);
        }

        @Override
        @Nullable Integer place(final E element) {
            final Integer put = own.get(element);
            if (put != null) {
                return put;
            }
            if (gone.contains(element)) {
                return null;
            }
            final Integer was = below.place(element);
            if (was == null) {
                return null;
            }
            int at = was;
            for (final ItemList.Edit<E> edit : edits) {
                switch (edit.kind()) {
                    case SET -> {
                        if (at == edit.index()) {
                            return null;
                        }
                    }
                    case INSERT -> {
                        if (at >= edit.index()) {
                            at++;
                        }
                    }
                    case REMOVE -> {
                        if (at == edit.index()) {
                            return null;
                        }
                        if (at > edit.index()) {
                            at--;
                        }
                    }
                }
            }
            return at;
        }

        @Override
        Base<E> base() {
            return below.base();
        }

        @Override
        int steps() {
            return below.steps() + 1;
        }

        @Override
        int edits() {
            return below.edits() + edits.size();
        }

        @Override
        void laid(final Set<E> elements, final List<Set<String>> touched) {
            below.laid(elements, touched);
            elements.addAll(own.keySet());
            elements.addAll(gone);
            for (int kind = 0; kind < maps.size(); kind++) {
                touched.get(kind).addAll(maps.get(kind).keySet());
            }
        }
    }

    /**
     * Steps pressed into one layer over the base: every element laid since the base with its place
     * now, the base's places they left, and every key laid with its elements now. Every other
     * element of the base keeps its order among the others, moved by the places left before it and
     * the places taken by laid elements.
     */
    static final class Pressed<E> extends ItemIndex<E> {

        private final Base<E> base;

        private final int edits;

        private final Map<E, Integer> own = new IdentityHashMap<>();

        /** The base's places the laid elements left, ascending. */
        private final int[] left;

        /** For the laid elements' places ascending, each place less the laid places before it. */
        private final int[] taken;

        private final List<Map<String, List<E>>> maps;

        private Pressed(final Base<E> base, final ItemIndex<E> top) {
            super(base.keys());
            this.base = base;
            this.edits = top.edits();
            final Set<E> elements = identities();
            final List<Set<String>> touched = keySets(base.keys().size());
            top.laid(elements, touched);
            final List<Integer> leftPlaces = new ArrayList<>();
            for (final E element : elements) {
                final Integer was = base.place(element);
                if (was != null) {
                    leftPlaces.add(was);
                }
                final Integer now = top.place(element);
                if (now != null) {
                    own.put(element, now);
                }
            }
            this.left = leftPlaces.stream().mapToInt(Integer::intValue).sorted().toArray();
            final int[] places =
                    own.values().stream().mapToInt(Integer::intValue).sorted().toArray();
            this.taken = new int[places.length];
            for (int i = 0; i < places.length; i++) {
                taken[i] = places[i] - i;
            }
            this.maps = held(touched, kind -> key -> List.copyOf(top.values(kind, key)));
        }

        @Override
        List<E> values(final int kind, final String key) {
            final List<E> held = maps.get(kind).get(key);
            return held != null ? held : base.values(kind, key);
        }

        @Override
        @Nullable Integer place(final E element) {
            final Integer put = own.get(element);
            if (put != null) {
                return put;
            }
            final Integer was = base.place(element);
            if (was == null || Arrays.binarySearch(left, was) >= 0) {
                return null;
            }
            // Its rank among the base's elements that stay, then past each laid place before it.
            final int rank = was - below(left, was);
            return rank + atMost(taken, rank);
        }

        /** How many of the ascending values lie below the one given. */
        private static int below(final int[] values, final int value) {
            int low = 0;
            int high = values.length;
            while (low < high) {
                final int middle = (low + high) >>> 1;
                if (values[middle] < value) {
                    low = middle + 1;
                } else {
                    high = middle;
                }
            }
            return low;
        }

        /** How many of the ascending values are at most the one given. */
        private static int atMost(final int[] values, final int value) {
            return below(values, value + 1);
        }

        @Override
        Base<E> base() {
            return base;
        }

        @Override
        int steps() {
            return 0;
        }

        @Override
        int edits() {
            return edits;
        }

        @Override
        void laid(final Set<E> elements, final List<Set<String>> touched) {
            elements.addAll(own.keySet());
            for (final int at : left) {
                elements.add(base.all.get(at));
            }
            for (int kind = 0; kind < maps.size(); kind++) {
                touched.get(kind).addAll(maps.get(kind).keySet());
            }
        }
    }
}
