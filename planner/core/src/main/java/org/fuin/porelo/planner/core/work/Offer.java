package org.fuin.porelo.planner.core.work;

import java.util.List;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.WorkOrder;
import org.jspecify.annotations.Nullable;

/** An offer's binding, terminal disposition and replay identities. */
public record Offer(
        String id,
        WorkOrder.Task arguments,
        NextStep.Binding binding,
        String status,
        @Nullable String task,
        @Nullable String containerId,
        @Nullable String machine,
        @Nullable String since,
        @Nullable Ended ended,
        String fingerprint,
        List<String> following,
        List<String> deferred,
        @Nullable SaveFailure refusal,
        boolean reviewAnyway,
        String reworkComment,
        NextStep.@Nullable Settings rework,
        @Nullable StartRefusal startRefusal,
        @Nullable Claim claim) {
    /** Starts with no deferred operator override and no refusal of its Start. */
    public Offer(
            final String id,
            final WorkOrder.Task arguments,
            final NextStep.Binding binding,
            final String status,
            final @Nullable String task,
            final @Nullable String containerId,
            final @Nullable String machine,
            final @Nullable String since,
            final @Nullable Ended ended,
            final String fingerprint,
            final List<String> following,
            final List<String> deferred,
            final @Nullable SaveFailure refusal) {
        this(
                id,
                arguments,
                binding,
                status,
                task,
                containerId,
                machine,
                since,
                ended,
                fingerprint,
                following,
                deferred,
                refusal,
                false,
                "",
                null,
                null);
    }

    /** An offer no Start of was refused. */
    public Offer(
            final String id,
            final WorkOrder.Task arguments,
            final NextStep.Binding binding,
            final String status,
            final @Nullable String task,
            final @Nullable String containerId,
            final @Nullable String machine,
            final @Nullable String since,
            final @Nullable Ended ended,
            final String fingerprint,
            final List<String> following,
            final List<String> deferred,
            final @Nullable SaveFailure refusal,
            final boolean reviewAnyway,
            final String reworkComment,
            final NextStep.@Nullable Settings rework) {
        this(
                id,
                arguments,
                binding,
                status,
                task,
                containerId,
                machine,
                since,
                ended,
                fingerprint,
                following,
                deferred,
                refusal,
                reviewAnyway,
                reworkComment,
                rework,
                null);
    }

    /** An offer whose issues the planner has not taken on the board. */
    public Offer(
            final String id,
            final WorkOrder.Task arguments,
            final NextStep.Binding binding,
            final String status,
            final @Nullable String task,
            final @Nullable String containerId,
            final @Nullable String machine,
            final @Nullable String since,
            final @Nullable Ended ended,
            final String fingerprint,
            final List<String> following,
            final List<String> deferred,
            final @Nullable SaveFailure refusal,
            final boolean reviewAnyway,
            final String reworkComment,
            final NextStep.@Nullable Settings rework,
            final @Nullable StartRefusal startRefusal) {
        this(
                id,
                arguments,
                binding,
                status,
                task,
                containerId,
                machine,
                since,
                ended,
                fingerprint,
                following,
                deferred,
                refusal,
                reviewAnyway,
                reworkComment,
                rework,
                startRefusal,
                null);
    }

    /**
     * @param taken the planner's take of the offer's issues, or null for none
     * @return the same offer with that take
     */
    public Offer withClaim(final @Nullable Claim taken) {
        return new Offer(
                id,
                arguments,
                binding,
                status,
                task,
                containerId,
                machine,
                since,
                ended,
                fingerprint,
                following,
                deferred,
                refusal,
                reviewAnyway,
                reworkComment,
                rework,
                startRefusal,
                taken);
    }

    /** Keeps replay dispositions and deferred ownership immutable. */
    public Offer {
        following = List.copyOf(following);
        deferred = List.copyOf(deferred);
    }
}
