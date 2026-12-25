package org.fuin.porelo.planner.core.deputy;

import java.time.Clock;
import java.util.Map;
import java.util.function.Consumer;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.ReleaseNeed;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.jspecify.annotations.Nullable;

/**
 * Keeps one assistant alive for each running plan of a project whose work rules name an assistant
 * role, as {@link PlanDeputies} keeps a deputy. A plan never waits for its assistant: what keeps
 * one from starting is told in the log alone.
 */
public final class PlanAssistants {

    /** How the tokens a plan's tasks used stand against the plan's own bound. */
    public enum Usage {
        /** Under it. */
        UNDER,
        /** At it, for the model an assistant starts with. */
        REACHED,
        /** Not measured since the planner started. */
        UNMEASURED
    }

    /** What a plan needs before its assistant does. */
    public interface Plans {

        /**
         * Whether nothing of the plan waits for its deputy.
         *
         * @param plan the plan's id
         * @return true where its deputy lives, or where the work rules name no deputy role
         */
        boolean deputyReady(String plan);

        /**
         * How the plan's usage stands.
         *
         * @param plan the plan's id
         * @param model the model an assistant starts with, or empty for its agent's own
         * @return the usage
         */
        Usage usage(String plan, String model);

        /**
         * The keys the plan's stock has to keep for others.
         *
         * @param plan the plan's id
         * @return what the plan's open work and its deputy still draw
         */
        ReleaseRepositories wanted(String plan);
    }

    private static final PlanTaskKind KIND = AssistantKind.INSTANCE;

    private final PlanDeputies.Project project;

    private final Plans plans;

    private final Consumer<String> told;

    private final PlanTaskKeeper keeper;

    /** What was told of each plan that goes on without its assistant, so each is told once. */
    private Map<String, String> said = Map.of();

    /**
     * Keeps the assistants of one project.
     *
     * @param project the project
     * @param porelo Porelo
     * @param plans what each plan needs first
     * @param live judges whether an assistant lives
     * @param clock the time source
     * @param told takes a line about a plan that goes on without its assistant
     */
    public PlanAssistants(
            final PlanDeputies.Project project,
            final PlanDeputies.Porelo porelo,
            final Plans plans,
            final LiveDeputy live,
            final Clock clock,
            final Consumer<String> told) {
        this.project = project;
        this.plans = plans;
        this.told = told;
        this.keeper =
                new PlanTaskKeeper(KIND, this::keeps, project, porelo, live, clock, () -> {}, told);
    }

    /** Looks after the assistant of each plan once: starts, replaces and stops what is due. */
    public synchronized void look() {
        keeper.look();
        final Map<String, String> why = keeper.why();
        why.forEach(
                (plan, words) -> {
                    if (!words.equals(said.get(plan))) {
                        told.accept(KIND.words().goesOnWithout(plan, words));
                    }
                });
        said = why;
    }

    /** The plan's own work and its deputy come first, for the usage bound and for the keys. */
    private @Nullable String keeps(final String plan, final KeyStocks.StockLeft.Count stock) {
        if (!plans.deputyReady(plan)) {
            return "";
        }
        switch (plans.usage(plan, project.rules().get().assistant().model())) {
            case UNMEASURED -> {
                return "";
            }
            case REACHED -> {
                return KIND.words().usageReached();
            }
            case UNDER -> {}
        }
        final ReleaseRepositories wanted = plans.wanted(plan);
        if (!wanted.known()) {
            return KIND.words().keysUnknown();
        }
        final int kept = wanted.wanted().values().stream().mapToInt(Integer::intValue).sum();
        final int left = stock.fitting(DeputyKeys.need(project.ownRepository().get()));
        return left > kept && spare(wanted, stock) ? null : KIND.words().keysKept(left, kept);
    }

    /** Whether each repository keeps the keys its tasks want, whichever key the assistant draws. */
    private static boolean spare(
            final ReleaseRepositories wanted, final KeyStocks.StockLeft.Count stock) {
        return wanted.wanted().entrySet().stream()
                .allMatch(
                        each ->
                                each.getValue() == 0
                                        || stock.fitting(
                                                        new ReleaseNeed(
                                                                each.getKey(),
                                                                wanted.wholeProject()))
                                                > each.getValue());
    }

    /**
     * Notes that a task called the planner, which is the life of a plan's assistant where the task
     * is one. Any other task changes nothing.
     *
     * @param key the key Porelo lists the calling task under
     */
    public void called(final String key) {
        keeper.called(key);
    }
}
