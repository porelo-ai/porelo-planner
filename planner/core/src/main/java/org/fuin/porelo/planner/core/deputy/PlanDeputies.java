package org.fuin.porelo.planner.core.deputy;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlanStarts;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.SignInAsks;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.jspecify.annotations.Nullable;

/**
 * Keeps one deputy alive for each running plan the person switched it on for, in a project whose
 * work rules name a deputy role: starts it, replaces one that ended, fell silent or whose
 * certificate ends, at most once an interval, and stops it with its plan or once it is switched
 * off. The plan never waits for it. Two never run for one plan: a new one starts only once Porelo
 * says that the one before is gone.
 */
public final class PlanDeputies implements PlanStarts.Deputies {

    /** How a plan stands. */
    public enum Standing {
        /** It runs. */
        RUNNING,
        /** It cannot be read now, so nothing of its deputy changes. */
        UNREAD
    }

    /**
     * The project whose plans have deputies.
     *
     * @param name its name
     * @param plans how each of its plans stands, by id; one not named is over or was never released
     * @param planName the name of a plan by its id, the id where it has none
     * @param rules its work rules as read last
     * @param ownRepository its own repository, or null where it is not known; Porelo settles a
     *     deputy there
     * @param vaultLocked whether the Porelo-Vault is locked
     * @param keysToCome whether the first keys of a plan, by its id, may still be certified, as the
     *     person released it just now
     * @param record its work record's deputies
     */
    public record Project(
            String name,
            Supplier<Map<String, Standing>> plans,
            UnaryOperator<String> planName,
            Supplier<Work> rules,
            Supplier<@Nullable String> ownRepository,
            BooleanSupplier vaultLocked,
            Predicate<String> keysToCome,
            DeputyWrites record) {}

    /**
     * Porelo as the deputies need it.
     *
     * @param starts its Start
     * @param lookup finds a task by its key
     * @param stops stops a task found by its key
     * @param stocks the stocks of certified keys
     * @param holds what keeps the account's starts back
     * @param tasks what its list says of a deputy's task
     * @param tools whether the project releases what the deputy's role needs
     * @param signIns how the agents are signed in, asked only where a deputy waits for one, and how
     *     often such a deputy is tried
     */
    public record Porelo(
            PoreloStarts starts,
            TaskLookup lookup,
            RunStops stops,
            KeyStocks stocks,
            StartsHolds holds,
            DeputyTasks tasks,
            DeputyTools tools,
            SignInAsks signIns) {}

    private static final PlanTaskKind KIND = DeputyKind.INSTANCE;

    private final Project project;

    private final PlanTaskUsage usage;

    private final PlanTaskKeeper keeper;

    private final Runnable shown;

    /** How each plan's deputy stood when that was last told, one switched off left out. */
    private Map<String, DeputyState> last = Map.of();

    /**
     * Keeps the deputies of one project.
     *
     * @param project the project
     * @param porelo Porelo
     * @param usage how the plans' usage stands, which keeps a deputy as any other task of a plan
     * @param live judges whether a deputy lives
     * @param clock the time source
     * @param changed told that a deputy began or ceased to live; must not wait
     * @param shown told that a deputy's state or its reason is another one, which no event of the
     *     plan says; must not wait
     * @param told takes a line about a plan whose deputy could not be looked after or whose start
     *     Porelo refused
     */
    public PlanDeputies(
            final Project project,
            final Porelo porelo,
            final PlanTaskUsage usage,
            final LiveDeputy live,
            final Clock clock,
            final Runnable changed,
            final Runnable shown,
            final Consumer<String> told) {
        this.project = project;
        this.shown = shown;
        this.usage = usage;
        this.keeper =
                new PlanTaskKeeper(
                        KIND,
                        (plan, stock) -> keeps(plan),
                        project,
                        porelo,
                        live,
                        clock,
                        changed,
                        told);
    }

    /** At a reached bound none starts, or deputies replaced one by one would spend on past it. */
    private @Nullable String keeps(final String plan) {
        return switch (usage.usage(plan, project.rules().get().deputy().model())) {
            case UNDER -> null;
            case REACHED -> KIND.words().usageReached();
            case UNMEASURED -> KIND.words().usageUnmeasured();
        };
    }

    /** Looks after the deputy of each plan once: starts, replaces and stops what is due. */
    public void look() {
        try {
            keeper.look();
        } catch (final RuntimeException failed) {
            show();
            throw failed;
        }
        show();
    }

    /**
     * Notes that a task called the planner, which is a plan's deputy's life where the task is one.
     * Any other task changes nothing.
     *
     * @param key the key Porelo lists the calling task under
     */
    public void called(final String key) {
        if (keeper.called(key)) {
            show();
        }
    }

    /** Tells once that a plan's deputy stands otherwise than before. */
    private void show() {
        final Map<String, DeputyState> now = new HashMap<>();
        for (final String plan : project.plans().get().keySet()) {
            final DeputyState state = state(plan, true);
            if (!state.equals(DeputyState.OFF)) {
                now.put(plan, state);
            }
        }
        synchronized (this) {
            if (now.equals(last)) {
                return;
            }
            last = now;
        }
        shown.run();
    }

    /**
     * How a plan's deputy stands now. Each way it can stand ends in exactly one answer here, so a
     * page never shows a deputy that runs beside why it does not.
     *
     * @param plan the plan's id
     * @param running whether the plan runs
     * @return its state
     */
    public DeputyState state(final String plan, final boolean running) {
        if (!running || !keepsKey(plan)) {
            return DeputyState.OFF;
        }
        if (!keeper.living(List.of(plan)).isEmpty()) {
            return new DeputyState(DeputyState.Kind.RUNNING, null);
        }
        final @Nullable String kept = keeper.why(plan);
        final @Nullable String why =
                kept == null && keeper.silent(plan) ? KIND.words().silent() : kept;
        // Ordered and not called yet, due at the next look, or the one before still ends.
        return why == null
                ? new DeputyState(DeputyState.Kind.STARTING, null)
                : new DeputyState(DeputyState.Kind.NOT_RUNNING, why);
    }

    /** A role that the work rules' faults may hide still counts. */
    @Override
    public boolean keepsKey(final String plan) {
        final Work work = project.rules().get();
        return KIND.on(KIND.kept(project.record().latest(), plan))
                && (KIND.role(work) != null || KIND.hidden(work));
    }
}
