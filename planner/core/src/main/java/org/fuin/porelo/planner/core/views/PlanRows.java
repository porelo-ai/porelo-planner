package org.fuin.porelo.planner.core.views;

import static org.fuin.porelo.planner.core.views.Rows.column;

import java.util.List;
import org.fuin.porelo.planner.core.plan.Placement;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.QueryRefusal;
import org.fuin.porelo.planner.core.query.Type;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.PlanStore;
import org.jspecify.annotations.Nullable;

/** The views of the project's plan: its head, its placements and its events. */
final class PlanRows {

    private static final List<Column> PLAN =
            List.of(
                    column("id", Type.STRING, false, "The plan's id."),
                    column("state", Type.STRING, false, "DRAFT, RUNNING or ENDED."),
                    column("revision", Type.INTEGER, false, "The revision of its last event."),
                    column("end", Type.TIME, false, "When the plan ends at the latest."),
                    column("tokens", Type.INTEGER, false, "Its usage bound in tokens."));

    private static final List<Column> PLACEMENTS =
            List.of(
                    column("groupId", Type.STRING, false, "The group placed, <story>:<issue>."),
                    column("lane", Type.STRING, false, "The lane, the agent that works it."),
                    column(
                            "subLane",
                            Type.STRING,
                            true,
                            "The sub-agent that works it, or null for the agent itself."),
                    column(
                            "repository",
                            Type.STRING,
                            true,
                            "The repository whose task works it, or null where not named."),
                    column("kind", Type.STRING, false, "The placement's kind, GROUP."),
                    column("position", Type.INTEGER, false, "Its place, counted from 1."),
                    column("reasonCode", Type.STRING, false, "Why it is placed there, as a code."),
                    column("reasonText", Type.STRING, false, "Why it is placed there, in words."));

    private static final List<Column> EVENTS =
            List.of(
                    column("revision", Type.INTEGER, false, "The event's revision."),
                    column("at", Type.TIME, false, "When it was made."),
                    column("kind", Type.STRING, false, "The event's kind."),
                    column("makerKind", Type.STRING, false, "Who made it, as a kind."),
                    column("makerRole", Type.STRING, true, "The role of a task that made it."),
                    column("makerTask", Type.STRING, true, "The offer of a task that made it."),
                    column("reasonCode", Type.STRING, false, "Why, as a code."),
                    column("reasonText", Type.STRING, false, "Why, in words."),
                    column("rule", Type.STRING, true, "The rule or right it was made under."),
                    column("subject", Type.STRING, false, "What it is about, by its id."));

    private PlanRows() {}

    /**
     * The views of the plan: a member of the project sees the plan, its placements and its events,
     * as {@code getPlan} and {@code getPlanEvents} answer them; a task's offer that made an event
     * only on a run the caller owns. A caller who sees no run sees none of the plan.
     */
    static List<View> views(final RunLookup lookup, final PlanReads plan) {
        return List.of(
                new View(
                        "plan",
                        "The project's plan.",
                        PLAN,
                        () -> head(lookup, plan),
                        Lookup.sorted(lookup.board())),
                new View(
                        "placements",
                        "The plan's placements, in order.",
                        PLACEMENTS,
                        () -> placements(lookup, plan),
                        Lookup.sorted(lookup.board())),
                new View(
                        "planEvents",
                        "The plan's events, in revision order.",
                        EVENTS,
                        () -> events(lookup, plan),
                        Lookup.sorted(lookup.board())));
    }

    private static List<@Nullable Object[]> head(final RunLookup lookup, final PlanReads reads) {
        final List<@Nullable Object[]> rows = Rows.list();
        final @Nullable Plan plan = read("plan", lookup, reads);
        if (plan != null) {
            rows.add(
                    Rows.row(
                            plan.id(),
                            plan.state().name(),
                            plan.revision(),
                            plan.bounds().end(),
                            plan.bounds().tokens()));
        }
        return rows;
    }

    private static List<@Nullable Object[]> placements(
            final RunLookup lookup, final PlanReads reads) {
        final List<@Nullable Object[]> rows = Rows.list();
        final @Nullable Plan plan = read("placements", lookup, reads);
        if (plan != null) {
            for (final Placement placed : plan.placements()) {
                rows.add(
                        Rows.row(
                                placed.group(),
                                placed.lane(),
                                placed.subLane(),
                                placed.repository(),
                                placed.kind(),
                                (long) placed.order(),
                                placed.reason().code(),
                                placed.reason().text()));
            }
        }
        return rows;
    }

    private static List<@Nullable Object[]> events(final RunLookup lookup, final PlanReads reads) {
        final List<@Nullable Object[]> rows = Rows.list();
        if (!lookup.visibility().seesPlan()) {
            return rows;
        }
        final List<PlanEvent> events;
        try {
            events = reads.events();
        } catch (final PlanStore.Unavailable unreadable) {
            throw QueryRefusal.viewUnavailable(
                    "planEvents", String.valueOf(unreadable.getMessage()));
        }
        for (final PlanEvent event : events) {
            final @Nullable String task = event.maker().task();
            rows.add(
                    Rows.row(
                            event.revision(),
                            event.at(),
                            event.kind().name(),
                            event.maker().kind().name(),
                            event.maker().role(),
                            task != null && owned(lookup, task) ? task : null,
                            event.reason().code(),
                            event.reason().text(),
                            event.rule(),
                            event.subject()));
        }
        return rows;
    }

    /** The plan for a member, null for anyone else; one that cannot be read refuses the view. */
    private static @Nullable Plan read(
            final String view, final RunLookup lookup, final PlanReads reads) {
        if (!lookup.visibility().seesPlan()) {
            return null;
        }
        try {
            return reads.plan();
        } catch (final PlanStore.Unavailable unreadable) {
            throw QueryRefusal.viewUnavailable(view, String.valueOf(unreadable.getMessage()));
        }
    }

    /** Whether the caller owns the run that holds an offer; an offer no run holds is no one's. */
    private static boolean owned(final RunLookup lookup, final String offer) {
        for (final Run run : lookup.snapshot().runs().values()) {
            for (final Offer each : run.offers()) {
                if (each.id().equals(offer)) {
                    return lookup.visibility().sees(run) && lookup.visibility().owns(run);
                }
            }
        }
        return false;
    }
}
