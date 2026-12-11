package org.fuin.porelo.planner.app;

import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanMakers;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Names the maker of a change by the call it is made in: a call over the person's socket is the
 * person's, a signed call a task's, by the role and offer of the task it names; a change made in no
 * call is the planner's, but for a group a call queued, which is named by the caller it was queued
 * for when the project's worker reads its moves. A task is found among the offers of the written
 * story's run where the write names one, its offer not ended first, else its latest; without a
 * story among every run's, where a task that offers of two runs name is given to no maker, as is a
 * task no offer names. No person's or account's name is ever kept.
 */
final class CallerMakers implements PlanMakers {

    /** The caller of the queued group whose moves this thread reads, or null for none. */
    private static final ThreadLocal<@Nullable Caller> QUEUED_BY = new ThreadLocal<>();

    /**
     * Reads a queued group's moves as made by the caller that queued it: the worker that writes it
     * serves no call, so the call's caller is the one the group keeps.
     *
     * @param caller the caller the group was queued for
     * @param read what reads the moves
     * @param <T> what it answers
     * @return what it answered
     */
    static <T> T queuedBy(final Caller caller, final java.util.function.Supplier<T> read) {
        final @Nullable Caller before = QUEUED_BY.get();
        QUEUED_BY.set(caller);
        try {
            return read.get();
        } finally {
            if (before == null) {
                QUEUED_BY.remove();
            } else {
                QUEUED_BY.set(before);
            }
        }
    }

    @Override
    public Maker maker(final Snapshot work) {
        return maker(work, null);
    }

    @Override
    public Maker maker(final Snapshot work, final @Nullable String story) {
        final @Nullable Caller queued = QUEUED_BY.get();
        final Caller caller;
        if (queued != null) {
            caller = queued;
        } else {
            final RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
            if (!(attributes instanceof ServletRequestAttributes served)) {
                return Maker.PLANNER;
            }
            caller = Caller.of(served.getRequest());
        }
        if (!caller.task()) {
            return Maker.PERSON;
        }
        final TaskPrincipal principal = TaskPrincipal.of(caller.name());
        if (principal == null) {
            throw new Unattributed("The call names no task Porelo certifies.");
        }
        final @Nullable Run written = story == null ? null : work.runs().get(story);
        @Nullable Maker found = null;
        if (written != null) {
            found = inRun(written, principal.task());
        } else {
            for (final Run run : work.runs().values()) {
                final @Nullable Maker maker = inRun(run, principal.task());
                if (found != null && maker != null && !found.equals(maker)) {
                    throw new Unattributed("Offers of more than one run name the call's task.");
                }
                found = found == null ? maker : found;
            }
        }
        if (found == null) {
            throw new Unattributed(
                    written == null
                            ? "No offer the work record holds names the call's task."
                            : "No offer of the written story's run names the call's task.");
        }
        return found;
    }

    /**
     * The task's maker by the offer of a run that names it, the one not ended first, else the last.
     */
    private static @Nullable Maker inRun(final Run run, final String task) {
        @Nullable Offer found = null;
        for (final Offer offer : run.offers()) {
            if (task.equals(offer.task())
                    && (found == null || offer.ended() == null || found.ended() != null)) {
                found = offer;
            }
        }
        return found == null ? null : Maker.task(found.binding().role().name(), found.id());
    }
}
