package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.plan.SaveMoves;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;

/**
 * Tells a project's plans the moves of the saves its outbox runs: the new states of each write read
 * against the running plans before the write, and written after it to the log of the plan they were
 * read from, found by its id. A command writes one item, which at most one running plan holds, so
 * its moves are one plan's. A project whose record keeps no plan, or whose work is not open yet,
 * keeps none due; its saves are noted on the board after them as before.
 */
final class OutboxPlanSaves implements CommandRunner.PlanSaves {

    private final Supplier<List<Plans>> plans;

    /**
     * Tells the plans given.
     *
     * @param plans the project's plans, none while none is kept or its work is not open
     */
    OutboxPlanSaves(final Supplier<List<Plans>> plans) {
        this.plans = plans;
    }

    @Override
    public Map<String, CommandOutbox.PlanDue> moving(final List<Command> commands) {
        final List<Map<String, String>> writes = new ArrayList<>();
        for (final Command command : commands) {
            final Map<String, String> states = new LinkedHashMap<>();
            if (command instanceof Command.Write write) {
                states.putAll(write.writes().stories());
                states.putAll(write.writes().issues());
            }
            writes.add(states);
        }
        final List<List<@Nullable SaveMoves>> byPlan = new ArrayList<>();
        for (final Plans plan : plans.get()) {
            byPlan.add(plan.moving(writes));
        }
        final Map<String, CommandOutbox.PlanDue> due = new LinkedHashMap<>();
        for (int at = 0; at < commands.size(); at++) {
            final List<@Nullable SaveMoves> found = new ArrayList<>();
            for (final List<@Nullable SaveMoves> moves : byPlan) {
                found.add(moves.get(at));
            }
            final String id = commands.get(at).id();
            final @Nullable SaveMoves one = one(id, found);
            if (one != null) {
                due.put(id, CommandOutbox.PlanDue.of(one));
            }
        }
        return due;
    }

    /**
     * The moves of a command told by the one plan that tells any, among those each running plan
     * read.
     *
     * @param command the command's id
     * @param found each running plan's moves of the command, null for none
     * @return the moves of the one plan that tells them, or null when none does
     * @throws IllegalStateException when two plans tell moves of the command: its item lies in two
     *     running plans, which no two plans may share, so neither tells it
     */
    static @Nullable SaveMoves one(final String command, final List<@Nullable SaveMoves> found) {
        @Nullable SaveMoves one = null;
        for (final @Nullable SaveMoves moves : found) {
            if (moves == null) {
                continue;
            }
            if (one != null) {
                throw new IllegalStateException(
                        "The command "
                                + LogText.of(command)
                                + " moves an item two running plans hold: "
                                + LogText.of(one.plan())
                                + " and "
                                + LogText.of(moves.plan()));
            }
            one = moves;
        }
        return one;
    }

    @Override
    public @Nullable String record(final String command, final CommandOutbox.PlanDue due) {
        final List<Plans> kept = plans.get();
        if (kept.isEmpty()) {
            return "the project keeps no plan";
        }
        for (final Plans plan : kept) {
            if (plan.id().equals(due.plan())) {
                return switch (plan.recordSave(command, due.saveMoves())) {
                    case RECORDED -> null;
                    case NO_PLAN_RUNS -> "no plan runs any more";
                    case ANOTHER_PLAN_RUNS -> "the plan it was saved under ended, and another runs";
                };
            }
        }
        return "the plan it was saved under is kept no more";
    }
}
