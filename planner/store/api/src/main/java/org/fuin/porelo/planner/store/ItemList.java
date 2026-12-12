package org.fuin.porelo.planner.store;

import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * An immutable list held as a balanced tree, so a list with one element set, put in or taken out
 * shares all but one path of the tree with the list it came from: such a change costs in the
 * logarithm of the list's size, never a copy of it. An element is read by its index in the same
 * time; the list is walked whole in its size.
 *
 * <p>A board holds its stories and issues in such lists, so a board laid with one changed item
 * keeps every other one as it is. The list notes the elements set, put in or taken out since a
 * board last checked it, so the next board checks only those.
 *
 * <p>What is derived from a list, such as a board's index, is held by the list. A list set, put in
 * or taken out carries on what the list it came from derived, with the edits made since, so what
 * can be laid from those edits is laid on it instead of derived from the whole list again.
 *
 * @param <E> the elements' type
 */
public final class ItemList<E extends @Nullable Object> extends AbstractList<E> {

    private static final ItemList<?> EMPTY = new ItemList<>(null, null, List.of(), List.of(), null);

    /** The most edits a list carries on what an earlier list derived; past them it derives anew. */
    private static final int MOST_EDITS = 256;

    private final @Nullable Node<E> root;

    /** What a board checked the list against, or null for a list no board checked. */
    private final @Nullable Object check;

    /** The elements put in since the check, a set one among them. */
    private final List<E> added;

    /** The elements taken out since the check, a set one's old value among them. */
    private final List<E> removed;

    /**
     * What was derived from this list alone, built once when first asked and held as long as the
     * list; a list set, put in or taken out is another list that derives its own.
     */
    private volatile @Nullable Object derived;

    /** What an earlier list derived, with the edits from it to this one, or null for none. */
    private final @Nullable Carried<E> carried;

    private ItemList(
            final @Nullable Node<E> root,
            final @Nullable Object check,
            final List<E> added,
            final List<E> removed,
            final @Nullable Carried<E> carried) {
        this.root = root;
        this.check = check;
        this.added = added;
        this.removed = removed;
        this.carried = carried;
    }

    /** What kind of edit made a list from the one before. */
    enum EditKind {
        /** One element replaced by another at its index. */
        SET,
        /** One element put in at an index, those from it on one further. */
        INSERT,
        /** One element taken out at an index, those after it one nearer. */
        REMOVE
    }

    /**
     * One edit that made a list from the one before, by the index it took effect at.
     *
     * @param kind the kind of edit
     * @param index the index, in the list it was made on
     * @param out the element taken out or replaced, null for one put in
     * @param in the element put in or set, null for one taken out
     * @param <E> the elements' type
     */
    record Edit<E extends @Nullable Object>(
            EditKind kind, int index, @Nullable E out, @Nullable E in) {}

    /**
     * What is derived from a list and laid on a later list from the edits made since.
     *
     * @param <E> the elements' type
     */
    interface Layable<E extends @Nullable Object> {

        /**
         * What is derived from a later list, laid from the edits that made it from the list this
         * was derived from.
         *
         * @param now the later list
         * @param edits the edits from the list this was derived from to the later one, in turn
         * @return what is derived from the later list, or null to derive it from the whole list
         */
        @Nullable Object laid(ItemList<E> now, List<Edit<E>> edits);
    }

    /** What an earlier list derived and the edits from it to this list, in turn. */
    private record Carried<E extends @Nullable Object>(Object base, List<Edit<E>> edits) {}

    /**
     * The list of the elements given, in their order.
     *
     * @param elements the elements
     * @param <E> their type
     * @return the list
     */
    public static <E extends @Nullable Object> ItemList<E> of(
            final Collection<? extends E> elements) {
        if (elements instanceof ItemList<?> held) {
            @SuppressWarnings("unchecked")
            final ItemList<E> same = (ItemList<E>) held;
            return same;
        }
        final List<E> all = new ArrayList<>(elements);
        return new ItemList<>(built(all, 0, all.size()), null, List.of(), List.of(), null);
    }

    /**
     * The empty list.
     *
     * @param <E> the elements' type
     * @return the list
     */
    @SuppressWarnings("unchecked")
    public static <E extends @Nullable Object> ItemList<E> empty() {
        return (ItemList<E>) EMPTY;
    }

    @Override
    public E get(final int index) {
        if (index < 0 || index >= size()) {
            throw new IndexOutOfBoundsException(index);
        }
        Node<E> at = java.util.Objects.requireNonNull(root);
        int i = index;
        while (true) {
            final int left = size(at.left);
            if (i < left) {
                at = java.util.Objects.requireNonNull(at.left);
            } else if (i == left) {
                return at.value;
            } else {
                i -= left + 1;
                at = java.util.Objects.requireNonNull(at.right);
            }
        }
    }

    @Override
    public int size() {
        return size(root);
    }

    @Override
    public Iterator<E> iterator() {
        return new Walk<>(root);
    }

    /**
     * This list with the element at an index replaced.
     *
     * @param index the index
     * @param element the element it holds then
     * @return the list
     */
    public ItemList<E> with(final int index, final E element) {
        if (index < 0 || index >= size()) {
            throw new IndexOutOfBoundsException(index);
        }
        final E before = get(index);
        return new ItemList<>(
                set(java.util.Objects.requireNonNull(root), index, element),
                check,
                noted(added, element),
                noted(removed, before),
                carry(new Edit<>(EditKind.SET, index, before, element)));
    }

    /**
     * This list with an element put in at an index, those from it on one further.
     *
     * @param index the index, at most the size
     * @param element the element
     * @return the list
     */
    public ItemList<E> inserted(final int index, final E element) {
        if (index < 0 || index > size()) {
            throw new IndexOutOfBoundsException(index);
        }
        return new ItemList<>(
                insert(root, index, element),
                check,
                noted(added, element),
                removed,
                carry(new Edit<>(EditKind.INSERT, index, null, element)));
    }

    /**
     * This list with the element at an index taken out, those after it one nearer.
     *
     * @param index the index
     * @return the list
     */
    public ItemList<E> without(final int index) {
        if (index < 0 || index >= size()) {
            throw new IndexOutOfBoundsException(index);
        }
        final E before = get(index);
        return new ItemList<>(
                remove(java.util.Objects.requireNonNull(root), index),
                check,
                added,
                noted(removed, before),
                carry(new Edit<>(EditKind.REMOVE, index, before, null)));
    }

    /** What a board checked the list against, or null for none. */
    @Nullable Object check() {
        return check;
    }

    /** The elements put in since the check. */
    List<E> added() {
        return added;
    }

    /** The elements taken out since the check. */
    List<E> removed() {
        return removed;
    }

    /**
     * What is derived from this list alone, built when first asked and then held by the list. Two
     * threads asking at once may both build it; each gets an equal value and one of them is held.
     *
     * @param kind the kind of what is derived; a list asked for another kind builds that anew
     * @param build builds it from the list
     * @param <D> its type
     * @return what is derived
     */
    <D> D derived(final Class<D> kind, final Function<? super ItemList<E>, ? extends D> build) {
        final Object held = derived;
        if (kind.isInstance(held)) {
            return kind.cast(held);
        }
        D made = null;
        final Carried<E> from = carried;
        // What an earlier list derived is laid from the edits since, when it can be.
        if (from != null
                && kind.isInstance(from.base())
                && from.base() instanceof Layable<?> base) {
            @SuppressWarnings("unchecked")
            final Object laid = ((Layable<E>) base).laid(this, from.edits());
            if (kind.isInstance(laid)) {
                made = kind.cast(laid);
            }
        }
        if (made == null) {
            made = build.apply(this);
        }
        derived = made;
        return made;
    }

    /**
     * What this list's next one carries on: what this list derived, else what it carries itself,
     * with the edit given; nothing once the edits grow past their most.
     */
    private @Nullable Carried<E> carry(final Edit<E> edit) {
        final Object held = derived;
        if (held instanceof Layable<?>) {
            return new Carried<>(held, List.of(edit));
        }
        final Carried<E> from = carried;
        if (from == null || from.edits().size() >= MOST_EDITS) {
            return null;
        }
        final List<Edit<E>> edits = new ArrayList<>(from.edits().size() + 1);
        edits.addAll(from.edits());
        edits.add(edit);
        return new Carried<>(from.base(), java.util.Collections.unmodifiableList(edits));
    }

    /** The same list, checked against what is given, with nothing put in or taken out since. */
    ItemList<E> checked(final Object against) {
        final ItemList<E> same = new ItemList<>(root, against, List.of(), List.of(), carried);
        // The same elements derive the same, so a board given this list keeps what it derived.
        same.derived = derived;
        return same;
    }

    /** The elements noted with one more, while a board checked the list; none else. */
    private List<E> noted(final List<E> list, final E one) {
        if (check == null) {
            return List.of();
        }
        final List<E> longer = new ArrayList<>(list.size() + 1);
        longer.addAll(list);
        longer.add(one);
        return java.util.Collections.unmodifiableList(longer);
    }

    /** One node of the tree: the elements of its left side, its own, then those of its right. */
    private static final class Node<E extends @Nullable Object> {
        private final @Nullable Node<E> left;
        private final @Nullable Node<E> right;
        private final E value;
        private final int size;
        private final int height;

        private Node(final @Nullable Node<E> left, final E value, final @Nullable Node<E> right) {
            this.left = left;
            this.right = right;
            this.value = value;
            this.size = size(left) + 1 + size(right);
            this.height = Math.max(height(left), height(right)) + 1;
        }
    }

    private static int size(final @Nullable Node<?> node) {
        return node == null ? 0 : node.size;
    }

    private static int height(final @Nullable Node<?> node) {
        return node == null ? 0 : node.height;
    }

    private static <E extends @Nullable Object> @Nullable Node<E> built(
            final List<E> all, final int from, final int to) {
        if (from >= to) {
            return null;
        }
        final int middle = (from + to) >>> 1;
        return new Node<>(built(all, from, middle), all.get(middle), built(all, middle + 1, to));
    }

    private static <E extends @Nullable Object> Node<E> set(
            final Node<E> node, final int index, final E element) {
        final int left = size(node.left);
        if (index < left) {
            return new Node<>(
                    set(java.util.Objects.requireNonNull(node.left), index, element),
                    node.value,
                    node.right);
        }
        if (index == left) {
            return new Node<>(node.left, element, node.right);
        }
        return new Node<>(
                node.left,
                node.value,
                set(java.util.Objects.requireNonNull(node.right), index - left - 1, element));
    }

    private static <E extends @Nullable Object> Node<E> insert(
            final @Nullable Node<E> node, final int index, final E element) {
        if (node == null) {
            return new Node<>(null, element, null);
        }
        final int left = size(node.left);
        if (index <= left) {
            return balanced(insert(node.left, index, element), node.value, node.right);
        }
        return balanced(node.left, node.value, insert(node.right, index - left - 1, element));
    }

    private static <E extends @Nullable Object> @Nullable Node<E> remove(
            final Node<E> node, final int index) {
        final int left = size(node.left);
        if (index < left) {
            return balanced(
                    remove(java.util.Objects.requireNonNull(node.left), index),
                    node.value,
                    node.right);
        }
        if (index > left) {
            return balanced(
                    node.left,
                    node.value,
                    remove(java.util.Objects.requireNonNull(node.right), index - left - 1));
        }
        if (node.left == null) {
            return node.right;
        }
        if (node.right == null) {
            return node.left;
        }
        // The first of the right side takes the node's place.
        final E next = get(node.right, 0);
        return balanced(node.left, next, remove(node.right, 0));
    }

    private static <E extends @Nullable Object> E get(final Node<E> node, final int index) {
        final int left = size(node.left);
        if (index < left) {
            return get(java.util.Objects.requireNonNull(node.left), index);
        }
        if (index == left) {
            return node.value;
        }
        return get(java.util.Objects.requireNonNull(node.right), index - left - 1);
    }

    /** A node of the sides given, turned so their heights differ by one at most. */
    private static <E extends @Nullable Object> Node<E> balanced(
            final @Nullable Node<E> left, final E value, final @Nullable Node<E> right) {
        final int lean = height(left) - height(right);
        if (lean > 1) {
            final Node<E> l = java.util.Objects.requireNonNull(left);
            if (height(l.left) >= height(l.right)) {
                return new Node<>(l.left, l.value, new Node<>(l.right, value, right));
            }
            final Node<E> lr = java.util.Objects.requireNonNull(l.right);
            return new Node<>(
                    new Node<>(l.left, l.value, lr.left),
                    lr.value,
                    new Node<>(lr.right, value, right));
        }
        if (lean < -1) {
            final Node<E> r = java.util.Objects.requireNonNull(right);
            if (height(r.right) >= height(r.left)) {
                return new Node<>(new Node<>(left, value, r.left), r.value, r.right);
            }
            final Node<E> rl = java.util.Objects.requireNonNull(r.left);
            return new Node<>(
                    new Node<>(left, value, rl.left),
                    rl.value,
                    new Node<>(rl.right, r.value, r.right));
        }
        return new Node<>(left, value, right);
    }

    /** Walks the tree in its order, holding one path at a time. */
    private static final class Walk<E extends @Nullable Object> implements Iterator<E> {
        private final Deque<Node<E>> path = new ArrayDeque<>();

        private Walk(final @Nullable Node<E> root) {
            down(root);
        }

        private void down(final @Nullable Node<E> from) {
            Node<E> at = from;
            while (at != null) {
                path.push(at);
                at = at.left;
            }
        }

        @Override
        public boolean hasNext() {
            return !path.isEmpty();
        }

        @Override
        public E next() {
            if (path.isEmpty()) {
                throw new NoSuchElementException();
            }
            final Node<E> at = path.pop();
            down(at.right);
            return at.value;
        }
    }
}
