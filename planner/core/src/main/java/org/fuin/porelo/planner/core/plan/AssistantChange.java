package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Ids;
import org.jspecify.annotations.Nullable;

/**
 * One change of a running plan's inputs by its assistant, within what the person set. It is kept in
 * the plan alone; the tracker is never written.
 */
public sealed interface AssistantChange {

    /** Why a name that is no issue's is refused. */
    String NO_ISSUE = "An issue is named by its id, as the plan names it.";

    /** The most characters a lane's name has. */
    int MOST_LANE = 255;

    /**
     * What is left of an issue from now on.
     *
     * @param issue the issue's id
     * @param minutes the minutes left
     */
    record RemainingEstimate(String issue, long minutes) implements AssistantChange {

        static final String MEMBER = "remainingEstimate";

        @Override
        public Map<String, String> members() {
            return Map.of(MEMBER, issue + "=" + minutes);
        }

        @Override
        public @Nullable String fault() {
            if (!Ids.isIssue(issue)) {
                return NO_ISSUE;
            }
            return minutes < 1 || minutes > Fields.MOST_ESTIMATE
                    ? "A remaining estimate is 1 to " + Fields.MOST_ESTIMATE + " minutes."
                    : null;
        }

        @Override
        public Inputs applied(final Inputs was, final Instant at) {
            final Map<String, Inputs.Remaining> remaining = new LinkedHashMap<>(was.remaining());
            remaining.put(issue, new Inputs.Remaining(Math.toIntExact(minutes), at));
            return inForce(was, was.subAgents(), was.wip(), remaining, was.planBlockers());
        }
    }

    /**
     * One more blocker of an issue, which counts in this plan alone.
     *
     * @param issue the issue that waits
     * @param blockedBy the issue it waits for
     */
    record PlanBlocker(String issue, String blockedBy) implements AssistantChange {

        static final String MEMBER = "planBlocker";

        @Override
        public Map<String, String> members() {
            return Map.of(MEMBER, issue + "=" + blockedBy);
        }

        @Override
        public @Nullable String fault() {
            return Ids.isIssue(issue) && Ids.isIssue(blockedBy) ? null : NO_ISSUE;
        }

        @Override
        public Inputs applied(final Inputs was, final Instant at) {
            final Map<String, List<String>> blockers = new LinkedHashMap<>(was.planBlockers());
            final List<String> by = new ArrayList<>(blockers.getOrDefault(issue, List.of()));
            by.add(blockedBy);
            blockers.put(issue, by);
            return inForce(was, was.subAgents(), was.wip(), was.remaining(), blockers);
        }
    }

    /**
     * How many sub-agents a lane has.
     *
     * @param lane the lane, as the placements name it
     * @param count how many
     */
    record SubAgents(String lane, long count) implements AssistantChange {

        @Override
        public Map<String, String> members() {
            return Map.of(InputsChange.SUB_AGENTS, lane + "=" + count);
        }

        @Override
        public @Nullable String fault() {
            if (lane.isEmpty() || lane.length() > MOST_LANE) {
                return "A lane is named by 1 to " + MOST_LANE + " characters.";
            }
            return count < 0 || count > PlanSchedule.MOST_SUB_AGENTS
                    ? "A lane has 0 to " + PlanSchedule.MOST_SUB_AGENTS + " sub-agents."
                    : null;
        }

        @Override
        public Inputs applied(final Inputs was, final Instant at) {
            final Map<String, Integer> subAgents = new LinkedHashMap<>(was.subAgents());
            subAgents.put(lane, Math.toIntExact(count));
            return inForce(was, subAgents, was.wip(), was.remaining(), was.planBlockers());
        }
    }

    /**
     * The most tasks at work at once.
     *
     * @param count the limit, or null to let the person's stand again, or none
     */
    record WipLimit(@Nullable Long count) implements AssistantChange {

        @Override
        public Map<String, String> members() {
            return Map.of(InputsChange.WIP, count == null ? "" : count.toString());
        }

        @Override
        public @Nullable String fault() {
            return count != null && (count < 1 || count > Integer.MAX_VALUE)
                    ? "A WIP limit is 1 to " + Integer.MAX_VALUE + "."
                    : null;
        }

        @Override
        public Inputs applied(final Inputs was, final Instant at) {
            final @Nullable Integer wip =
                    count == null ? was.person().wip() : Integer.valueOf(Math.toIntExact(count));
            return inForce(was, was.subAgents(), wip, was.remaining(), was.planBlockers());
        }
    }

    /**
     * The change as an event's members of strings.
     *
     * @return the members
     */
    Map<String, String> members();

    /**
     * What is out of its bounds in the change, whatever the plan holds.
     *
     * @return the words, or null when nothing is
     */
    @Nullable String fault();

    /**
     * Inputs with this change in force.
     *
     * @param was the inputs before
     * @param at when the change was made
     * @return the inputs
     */
    Inputs applied(Inputs was, Instant at);

    /**
     * The change an event's members name.
     *
     * @param members the members, as {@link #members()} writes them; another is passed over
     * @return the change
     */
    static AssistantChange read(final Map<String, String> members) {
        final @Nullable String remaining = members.get(RemainingEstimate.MEMBER);
        if (remaining != null) {
            return new RemainingEstimate(name(remaining), Long.parseLong(value(remaining)));
        }
        final @Nullable String blocker = members.get(PlanBlocker.MEMBER);
        if (blocker != null) {
            return new PlanBlocker(name(blocker), value(blocker));
        }
        final @Nullable String subAgents = members.get(InputsChange.SUB_AGENTS);
        if (subAgents != null) {
            return new SubAgents(name(subAgents), Long.parseLong(value(subAgents)));
        }
        final String wip =
                Objects.requireNonNull(
                        members.get(InputsChange.WIP), "a task's change of the inputs");
        return new WipLimit(wip.isEmpty() ? null : Long.valueOf(wip));
    }

    private static String name(final String pair) {
        return pair.substring(0, pair.lastIndexOf('='));
    }

    private static String value(final String pair) {
        return pair.substring(pair.lastIndexOf('=') + 1);
    }

    private static Inputs inForce(
            final Inputs was,
            final Map<String, Integer> subAgents,
            final @Nullable Integer wip,
            final Map<String, Inputs.Remaining> remaining,
            final Map<String, List<String>> planBlockers) {
        return new Inputs(
                was.order(),
                was.estimates(),
                was.blockers(),
                subAgents,
                wip,
                was.waits(),
                was.person(),
                remaining,
                planBlockers,
                was.subAgentsMost());
    }
}
