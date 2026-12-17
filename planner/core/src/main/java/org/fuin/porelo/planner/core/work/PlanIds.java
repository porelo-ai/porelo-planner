package org.fuin.porelo.planner.core.work;

import java.util.regex.Pattern;

/**
 * The form of a plan's id: 1 to 64 of {@code a-z}, {@code 0-9} and {@code -}, which a run names and
 * which names the plan's own folder on the disk, so it can never step out of it.
 */
public final class PlanIds {

    private static final Pattern FORM = Pattern.compile("[a-z0-9-]{1,64}");

    private PlanIds() {}

    /**
     * Whether an id has a plan id's form.
     *
     * @param id the id
     * @return whether it has
     */
    public static boolean valid(final String id) {
        return FORM.matcher(id).matches();
    }
}
