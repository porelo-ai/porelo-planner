package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** An index laid from a list's edits answers as the index of the whole list. */
class ItemIndexTest {

    /** An element with an id, maybe a parent, and tags it may give twice. */
    private record Item(String id, @Nullable String parent, List<String> tags) {}

    private static final List<ItemIndex.Keys<Item>> KEYS =
            List.of(
                    item -> List.of(item.id()),
                    item -> item.parent() == null ? List.of() : List.of(item.parent()),
                    Item::tags);

    /** The index a list derives, laid from its edits as a board's halves are. */
    private static final class Held implements ItemList.Layable<Item> {
        private final ItemIndex<Item> index;

        private Held(final ItemIndex<Item> index) {
            this.index = index;
        }

        @Override
        public @Nullable Object laid(
                final ItemList<Item> now, final List<ItemList.Edit<Item>> edits) {
            final ItemIndex<Item> laid = index.laid(edits);
            return laid == null ? null : new Held(laid);
        }
    }

    private static ItemIndex<Item> indexOf(final ItemList<Item> list) {
        return list.derived(Held.class, all -> new Held(ItemIndex.whole(KEYS, all))).index;
    }

    @Test
    void eachLaidIndexAnswersAsTheWholeIndexOfItsList() {
        // Harm: an index laid from a list's edits places an item where the list does not hold it,
        // or answers a key with an item gone or without one put in, so a board laid with a change
        // shows a story's issues, an issue's sub-issues or its blockers wrong, and every answer
        // built on the board's index after it is wrong as well.
        final Random random = new Random(695);
        final List<Item> start = new ArrayList<>();
        for (int at = 0; at < 120; at++) {
            start.add(item(random, at));
        }
        ItemList<Item> list = ItemList.of(start);
        indexOf(list);
        int steps = 0;
        int pressed = 0;
        int whole = 0;
        int number = start.size();
        final List<Item> gone = new ArrayList<>();
        for (int round = 0; round < 400; round++) {
            final int edits = 1 + random.nextInt(3);
            for (int edit = 0; edit < edits; edit++) {
                final int kind = random.nextInt(4);
                if (kind == 0 || list.size() < 10) {
                    list = list.inserted(random.nextInt(list.size() + 1), item(random, number++));
                } else if (kind == 1) {
                    final int at = random.nextInt(list.size());
                    gone.add(list.get(at));
                    list = list.with(at, item(random, number++));
                } else if (kind == 2) {
                    final int at = random.nextInt(list.size());
                    gone.add(list.get(at));
                    list = list.without(at);
                } else {
                    // The same item taken out and put in elsewhere.
                    final int at = random.nextInt(list.size());
                    final Item moved = list.get(at);
                    list = list.without(at);
                    list = list.inserted(random.nextInt(list.size() + 1), moved);
                }
            }
            // A list now and then not asked carries the edits on to the next one asked.
            if (random.nextInt(4) == 0) {
                continue;
            }
            final ItemIndex<Item> laid = indexOf(list);
            if (laid instanceof ItemIndex.Step<Item>) {
                steps++;
            } else if (laid instanceof ItemIndex.Pressed<Item>) {
                pressed++;
            } else {
                whole++;
            }
            final ItemIndex<Item> expected = ItemIndex.whole(KEYS, list);
            for (final Item item : list) {
                assertThat(laid.place(item))
                        .as("the place of %s in round %d", item.id(), round)
                        .isEqualTo(expected.place(item));
                for (int key = 0; key < KEYS.size(); key++) {
                    for (final String given : KEYS.get(key).of(item)) {
                        assertThat(laid.values(key, given))
                                .as("key %d %s in round %d", key, given, round)
                                .usingElementComparator(ItemIndexTest::same)
                                .containsExactlyElementsOf(expected.values(key, given));
                    }
                }
            }
            for (final Item item : gone) {
                assertThat(laid.place(item))
                        .as("the place of %s, taken out or replaced, in round %d", item.id(), round)
                        .isEqualTo(expected.place(item));
                for (int key = 0; key < KEYS.size(); key++) {
                    for (final String given : KEYS.get(key).of(item)) {
                        assertThat(laid.values(key, given))
                                .as("key %d %s, of an item gone, in round %d", key, given, round)
                                .usingElementComparator(ItemIndexTest::same)
                                .containsExactlyElementsOf(expected.values(key, given));
                    }
                }
            }
        }
        assertThat(steps).as("the lists laid as a step").isGreaterThan(100);
        assertThat(pressed).as("the lists whose steps were pressed into one layer").isPositive();
        assertThat(whole).as("the lists indexed whole again past their edits").isPositive();
    }

    @Test
    void aListHoldingOneItemTwiceIsIndexedWhole() {
        // Harm: an item held twice has two places, and a laid index keeps only one of them, so
        // a list laid from such a list places an item the list no longer holds there.
        final Item twice = new Item("A1", null, List.of());
        ItemList<Item> list = ItemList.of(List.of(twice, new Item("A2", null, List.of()), twice));
        indexOf(list);
        list = list.without(0);
        final ItemIndex<Item> laid = indexOf(list);
        assertThat(laid).as("the index of the list edited").isInstanceOf(ItemIndex.Base.class);
        assertThat(laid.place(twice)).as("the place of the item left once").isEqualTo(1);
    }

    /** Items compared by identity, as the index tells them apart. */
    private static int same(final Item one, final Item other) {
        return one == other ? 0 : 1;
    }

    /** An item with a parent among the first ones or none, and up to two tags of a few. */
    private static Item item(final Random random, final int number) {
        final String parent = random.nextInt(3) == 0 ? null : "I" + random.nextInt(20);
        final List<String> tags = new ArrayList<>();
        for (int tag = random.nextInt(3); tag > 0; tag--) {
            tags.add("T" + random.nextInt(6));
        }
        return new Item(
                "I" + (random.nextInt(5) == 0 ? random.nextInt(number + 1) : number), parent, tags);
    }
}
