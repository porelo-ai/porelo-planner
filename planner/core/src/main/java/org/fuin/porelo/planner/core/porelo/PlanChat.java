package org.fuin.porelo.planner.core.porelo;

import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.RunPlace;
import org.jspecify.annotations.Nullable;

/**
 * The chat of a plan, named after the plan, and which of the plan's tasks are in it: the one rule
 * both a start's {@code conversation} and the words of its order follow.
 */
public final class PlanChat {

    /** A conversation's name as Porelo takes it. */
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,47}");

    private PlanChat() {}

    /**
     * The name of a plan's chat.
     *
     * @param plan the plan's id
     * @return the name, or null where the id is empty, too long or else no name Porelo takes
     */
    public static @Nullable String name(final String plan) {
        final String name = "plan-" + plan;
        return !plan.isEmpty() && NAME.matcher(name).matches() ? name : null;
    }

    /**
     * The chat a task is started in. A task started again works at its own place and keeps the chat
     * of its first start; one at another task's waiting push or at a pull request reads what nobody
     * has reviewed, so none of it may reach a chat. Both have a place, and every other task has
     * none.
     *
     * @param plan the id of the plan its run belongs to, or null for a run in no plan
     * @param place where the task works, or null for a new task at a gate push of its own
     * @return the chat's name, or null for a task in no chat
     */
    public static @Nullable String of(final @Nullable String plan, final @Nullable RunPlace place) {
        return plan == null || place != null ? null : name(plan);
    }

    /**
     * What an order says of the chat its task is started in.
     *
     * @param conversation the chat's name, or null for a task in no chat
     * @return the paragraph that follows the order's own, empty for a task in no chat
     */
    public static String words(final @Nullable String conversation) {
        return conversation == null
                ? ""
                : "\n\nThis task is in its plan's chat "
                        + conversation
                        + ", with other tasks of the plan. Agree there what you deliver to each"
                        + " other and what you wait for, and open each message with the name of"
                        + " the agent it is for.";
    }
}
