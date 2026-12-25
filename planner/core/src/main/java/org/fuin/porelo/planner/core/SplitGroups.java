package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * The ids of the saves a split makes. Each tells by itself that it is a split's of its plan, so a
 * reader of the ended saves knows it also after the split is forgotten.
 */
final class SplitGroups {

    private SplitGroups() {}

    /** Draws the id of a new issue's save. */
    static String drawn(final String plan) {
        return of(plan, UUID.randomUUID().getMostSignificantBits());
    }

    /** The id of the save that moves the issue another save made, always the same. */
    static String move(final String plan, final String group) {
        return of(plan, named("move " + group).getMostSignificantBits());
    }

    /** Whether a save is one of a split of the plan. */
    static boolean is(final String plan, final String group) {
        try {
            return of(plan, UUID.fromString(group).getMostSignificantBits()).equals(group);
        } catch (final IllegalArgumentException otherForm) {
            return false;
        }
    }

    /** An id whose second half names its first half and the plan. */
    private static String of(final String plan, final long first) {
        final long second = named("split " + plan + " " + first).getLeastSignificantBits();
        return new UUID(first, second).toString();
    }

    private static UUID named(final String text) {
        return UUID.nameUUIDFromBytes(text.getBytes(StandardCharsets.UTF_8));
    }
}
