package org.fuin.porelo.planner.core.porelo;

import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * Which offers the planner starts by itself, so the starter and the count of keys a plan wants
 * answer the same.
 */
public final class StartRule {

    private StartRule() {}

    /**
     * Why the planner does not start an offer, or null where it does: it starts what is pressed or
     * unattended, by a role that starts no one.
     *
     * @param offered the offer
     * @param pressed whether the person pressed for this one offer
     * @return the reason in words, or null
     */
    public static @Nullable String notOurs(final Offered offered, final boolean pressed) {
        final var task = offered.task();
        final Role role = task.role();
        if (role == null) {
            return "The task has no role, so the person starts it.";
        }
        final boolean starts = role.rights().contains(Role.Right.START);
        if (starts || role.rights().contains(Role.Right.STOP)) {
            return "The task's role has the right to "
                    + (starts ? "start" : "stop")
                    + " other tasks, so the person starts it.";
        }
        return pressed || task.mode().equals("UNATTENDED")
                ? null
                : "The task runs with the person and was not pressed, so the planner starts none.";
    }

    /**
     * Whether the planner starts the offer from its run's stock, with no press: it waits to be
     * started, unattended, by a role that starts no one.
     *
     * @param run the offer's run
     * @param offer the offer
     * @param board the board as it stands
     * @param work the project's work rules
     * @return true where a start of it draws a key of the plan's stock
     */
    public static boolean drawsFromRun(
            final Run run, final Offer offer, final Board board, final Work work) {
        return waits(run, offer, board, work)
                && notOurs(new Offered(offer.id(), offer.arguments()), false) == null;
    }

    /**
     * Whether the offer waits to be started, whoever starts it: its run goes on, it is offered, not
     * refused, and no waiting place offer.
     *
     * @param run the offer's run
     * @param offer the offer
     * @param board the board as it stands
     * @param work the project's work rules
     * @return true where the offer waits for a start
     */
    public static boolean waits(
            final Run run, final Offer offer, final Board board, final Work work) {
        if (run.stopped()
                || run.halted()
                || !offer.status().equals("OFFERED")
                || offer.startRefusal() != null
                || offer.refusal() != null) {
            return false;
        }
        // A place offer whose issue is no longer free waits until it is, as the story's read says.
        final Set<String> waiting =
                WorkRun.placeStarts(run).stream()
                        .map(Offered::offer)
                        .collect(Collectors.toCollection(java.util.HashSet::new));
        WorkRun.placeStarts(run, board, work).forEach(free -> waiting.remove(free.offer()));
        return !waiting.contains(offer.id());
    }
}
