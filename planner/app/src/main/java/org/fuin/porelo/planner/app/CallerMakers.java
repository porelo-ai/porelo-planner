package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanMakers;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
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
 * task no offer names. A plan's deputy or assistant, which stands in no run, is found by the key of
 * its Start. No person's or account's name is ever kept.
 */
final class CallerMakers implements PlanMakers {

    @Override
    public Maker maker(final Snapshot work) {
        return maker(work, null);
    }

    @Override
    public Maker maker(final Snapshot work, final @Nullable String story) {
        final RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes served)) {
            return Maker.PLANNER;
        }
        final Caller caller = Caller.of(served.getRequest());
        if (!caller.task()) {
            return Maker.PERSON;
        }
        final TaskPrincipal principal = TaskPrincipal.of(caller.name());
        if (principal == null) {
            throw new Unattributed("The call names no task Porelo certifies.");
        }
        final @Nullable Maker standing = standing(work, served.getRequest());
        if (standing != null) {
            return standing;
        }
        final List<Run> written = story == null ? List.of() : RunKeys.ofStory(work, story);
        @Nullable Maker found = null;
        if (!written.isEmpty()) {
            found = ofRuns(written, principal.task());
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
                    written.isEmpty()
                            ? "No offer the work record holds names the call's task."
                            : "No offer of the written story's run names the call's task.");
        }
        return found;
    }

    /**
     * The plan's deputy or its assistant where it makes the call, also while it is being stopped:
     * by its role and the key of its Start, as its writes name it. It is known by that key alone,
     * which Porelo lists the calling task under, since the record keeps its container and not the
     * name it calls by.
     */
    private static @Nullable Maker standing(final Snapshot work, final HttpServletRequest request) {
        final @Nullable Object key = request.getAttribute(PlanCallers.KEY);
        for (final Map.Entry<String, PlanDeputy> each : work.planTasks()) {
            final PlanDeputy.@Nullable Current current = each.getValue().current();
            if (current != null && current.key().equals(key)) {
                return Maker.task(current.role().name(), current.key());
            }
        }
        return null;
    }

    @Override
    public Maker saved(final Snapshot work, final String story, final String caller) {
        if (caller.isEmpty()) {
            return Maker.PERSON;
        }
        final TaskPrincipal principal = TaskPrincipal.of(caller);
        if (principal == null) {
            return Maker.label(caller);
        }
        @Nullable Maker found = ofRuns(RunKeys.ofStory(work, story), principal.task());
        if (found == null) {
            for (final Run run : work.runs().values()) {
                final @Nullable Maker maker = inRun(run, principal.task());
                if (found != null && maker != null && !found.equals(maker)) {
                    // Two runs' offers name it: which of them moved the item is not known.
                    return Maker.label(caller);
                }
                found = found == null ? maker : found;
            }
        }
        return found == null ? Maker.label(caller) : found;
    }

    /** The task's maker by the first of a story's runs whose offer names it. */
    private static @Nullable Maker ofRuns(final List<Run> runs, final String task) {
        for (final Run run : runs) {
            final @Nullable Maker maker = inRun(run, task);
            if (maker != null) {
                return maker;
            }
        }
        return null;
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
        return found == null ? null : Maker.task(found.binding().roleName(), found.id());
    }
}
