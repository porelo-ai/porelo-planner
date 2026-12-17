package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/**
 * The plan's events of the items of its scope that one board shows moved against the board before:
 * each story of a running plan and each of its issues whose state differs is one {@code
 * ISSUE_MOVED} event, the story's first, then its issues in the scope's order. An item either board
 * does not hold is left out, as nothing moved it.
 */
public final class BoardMoves {

    private BoardMoves() {}

    /**
     * The events of what moved.
     *
     * @param plan the plan, or null for none
     * @param before the board before
     * @param after the board after
     * @param maker who moved them
     * @param reason why
     * @param now the time
     * @return the events, each numbered 0; none while no plan runs
     */
    public static List<PlanEvent> events(
            final @Nullable Plan plan,
            final Board before,
            final Board after,
            final Maker maker,
            final Reason reason,
            final Instant now) {
        final List<PlanEvent> events = new ArrayList<>();
        if (plan == null || !plan.running()) {
            return events;
        }
        // An issue of no story is its own owner: no story of that id moves, its own move is its.
        for (final Map.Entry<String, List<String>> story : plan.scope().byRun().entrySet()) {
            moved(
                            story.getKey(),
                            before.story(story.getKey()).map(Story::state),
                            after.story(story.getKey()).map(Story::state))
                    .ifPresent(
                            change ->
                                    events.add(event(story.getKey(), change, maker, reason, now)));
            for (final String issue : story.getValue()) {
                moved(
                                story.getKey(),
                                before.issue(issue).map(Issue::state),
                                after.issue(issue).map(Issue::state))
                        .ifPresent(change -> events.add(event(issue, change, maker, reason, now)));
            }
        }
        return events;
    }

    private static Optional<Map<String, String>> moved(
            final String story, final Optional<String> from, final Optional<String> to) {
        if (from.isEmpty() || to.isEmpty() || from.get().equals(to.get())) {
            return Optional.empty();
        }
        final Map<String, String> change = new LinkedHashMap<>();
        change.put("story", story);
        change.put("from", from.get());
        change.put("to", to.get());
        return Optional.of(change);
    }

    private static PlanEvent event(
            final String subject,
            final Map<String, String> change,
            final Maker maker,
            final Reason reason,
            final Instant now) {
        return new PlanEvent(0, now, EventKind.ISSUE_MOVED, maker, reason, null, subject, change);
    }
}
