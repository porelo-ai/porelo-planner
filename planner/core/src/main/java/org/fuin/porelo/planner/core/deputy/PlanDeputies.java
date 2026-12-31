package org.fuin.porelo.planner.core.deputy;

import java.time.Clock;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.RunStops;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.PlanStarts;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.SignInAsks;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.jspecify.annotations.Nullable;

/**
 * Keeps one deputy alive for each running plan of a project whose work rules name a deputy role:
 * starts it before anything else of the plan, replaces one that ended, fell silent or whose
 * certificate ends, at most once an interval, and stops it with its plan. Two never run for one
 * plan: a new one starts only once Porelo says that the one before is gone.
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
     * @param record its work record's deputies
     */
    public record Project(
            String name,
            Supplier<Map<String, Standing>> plans,
            UnaryOperator<String> planName,
            Supplier<Work> rules,
            Supplier<@Nullable String> ownRepository,
            BooleanSupplier vaultLocked,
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

    /** Whether the rules named a deputy role when they could last tell, or null before that. */
    private volatile @Nullable Boolean wantedAtLast;

    /**
     * Keeps the deputies of one project.
     *
     * @param project the project
     * @param porelo Porelo
     * @param usage how the plans' usage stands, which keeps a deputy as any other task of a plan
     * @param live judges whether a deputy lives
     * @param clock the time source
     * @param changed told that a deputy began or ceased to live; must not wait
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
            final Consumer<String> told) {
        this.project = project;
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
            case UNMEASURED -> "";
        };
    }

    /** Looks after the deputy of each plan once: starts, replaces and stops what is due. */
    public void look() {
        keeper.look();
    }

    /**
     * Notes that a task called the planner, which is a plan's deputy's life where the task is one.
     * Any other task changes nothing.
     *
     * @param key the key Porelo lists the calling task under
     */
    public void called(final String key) {
        keeper.called(key);
    }

    @Override
    public Map<String, PlanHeld> missing(final Collection<String> plans) {
        if (!wanted()) {
            return Map.of();
        }
        final Set<String> living = keeper.living(plans);
        final Map<String, PlanHeld> held = new LinkedHashMap<>();
        for (final String plan : plans) {
            if (!living.contains(plan)) {
                final @Nullable String words = keeper.why(plan);
                held.put(
                        plan,
                        words == null
                                ? new PlanHeld(PlanHeld.Code.NO_DEPUTY)
                                : new PlanHeld(PlanHeld.Code.NO_DEPUTY, words, List.of()));
            }
        }
        return held;
    }

    @Override
    public boolean wanted() {
        final Work work = project.rules().get();
        if (!KIND.hidden(work)) {
            wantedAtLast = KIND.role(work) != null;
            return wantedAtLast;
        }
        final @Nullable Boolean before = wantedAtLast;
        // A planner begun anew knows it from the deputies its record keeps.
        return before != null ? before : !KIND.kept(project.record().latest()).isEmpty();
    }
}
