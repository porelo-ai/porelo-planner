package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.plan.SaveMoves;
import org.fuin.porelo.planner.store.Command;
import org.jspecify.annotations.Nullable;

/**
 * Tells a project's plan the moves of the saves its outbox runs: the new states of each write read
 * against the plan before the write, and written to the plan's log by the command's id after it. A
 * project whose record keeps no plan, or whose work is not open yet, keeps none due; its saves are
 * noted on the board after them as before.
 */
final class OutboxPlanSaves implements CommandRunner.PlanSaves {

    private final Supplier<@Nullable Plans> plans;

    /**
     * Tells the plan given.
     *
     * @param plans the project's plan, or null while none is kept
     */
    OutboxPlanSaves(final Supplier<@Nullable Plans> plans) {
        this.plans = plans;
    }

    @Override
    public Map<String, CommandOutbox.PlanDue> moving(final List<Command> commands) {
        final @Nullable Plans plan = plans.get();
        if (plan == null) {
            return Map.of();
        }
        final List<Map<String, String>> writes = new ArrayList<>();
        for (final Command command : commands) {
            final Map<String, String> states = new LinkedHashMap<>();
            if (command instanceof Command.Write write) {
                states.putAll(write.writes().stories());
                states.putAll(write.writes().issues());
            }
            writes.add(states);
        }
        final List<@Nullable SaveMoves> moves = plan.moving(writes);
        final Map<String, CommandOutbox.PlanDue> due = new LinkedHashMap<>();
        for (int at = 0; at < commands.size(); at++) {
            final @Nullable SaveMoves each = moves.get(at);
            if (each != null) {
                due.put(commands.get(at).id(), CommandOutbox.PlanDue.of(each));
            }
        }
        return due;
    }

    @Override
    public @Nullable String record(final String command, final CommandOutbox.PlanDue due) {
        final @Nullable Plans plan = plans.get();
        if (plan == null) {
            return "the project keeps no plan";
        }
        return switch (plan.recordSave(command, due.saveMoves())) {
            case RECORDED -> null;
            case NO_PLAN_RUNS -> "no plan runs any more";
            case ANOTHER_PLAN_RUNS -> "the plan it was saved under ended, and another runs";
        };
    }
}
