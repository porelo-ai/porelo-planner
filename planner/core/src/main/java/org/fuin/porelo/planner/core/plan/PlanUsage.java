package org.fuin.porelo.planner.core.plan;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.work.Run;
import org.jspecify.annotations.Nullable;

/**
 * What the tasks of one running plan used against the plan's own bounds. A sum that is not known
 * whole counts as reached, so a plan never goes past its bound unseen.
 *
 * @param plan the plan's id
 * @param total the plan's bound over every task, with what its tasks used
 * @param models each model's bound, with what the tasks of that model used, in the bounds' order
 */
public record PlanUsage(String plan, Used total, List<Used> models) {

    /** Keeps the models. */
    public PlanUsage {
        models = List.copyOf(models);
    }

    /**
     * One bound and the tokens used against it, cache reads included.
     *
     * @param model the model the bound is for, or null for the plan's total
     * @param bound the bound
     * @param tokens the tokens used, or null where Porelo's records do not give them whole
     */
    public record Used(@Nullable String model, long bound, @Nullable Long tokens) {

        /**
         * @return whether the bound is reached, an unknown sum taken as reached
         */
        public boolean reached() {
            return tokens == null || tokens >= bound;
        }
    }

    /**
     * Sums what a running plan's tasks used.
     *
     * @param plan the plan
     * @param runs the runs the work record holds, read before the records, so each task a run names
     *     has its record
     * @param started the offers of the plan its log names as started, or null where it does not
     *     tell them all
     * @param records the task records of the plan's time at least, or null where Porelo did not
     *     answer
     * @return the sums; null while the work record holds no run of the plan and no record is its
     *     deputy's or its assistant's
     */
    public static @Nullable PlanUsage of(
            final Plan plan,
            final Map<String, Run> runs,
            final @Nullable Set<String> started,
            final @Nullable List<TaskRecord> records) {
        if (!PlanList.used(plan, runs, records)) {
            return null;
        }
        final @Nullable List<TaskRecord> own =
                records == null || started == null
                        ? null
                        : PlanList.ownRecords(plan, runs, started, records);
        final List<Used> models = new ArrayList<>();
        plan.bounds()
                .perModel()
                .forEach((model, bound) -> models.add(new Used(model, bound, ofModel(model, own))));
        return new PlanUsage(
                plan.id(),
                new Used(null, plan.bounds().tokens(), own == null ? null : PlanList.sum(own)),
                models);
    }

    /**
     * What a plan used where Porelo does not answer.
     *
     * @param plan the plan
     * @return its bounds, every sum unknown
     */
    public static PlanUsage unknown(final Plan plan) {
        final List<Used> models = new ArrayList<>();
        plan.bounds()
                .perModel()
                .forEach((model, bound) -> models.add(new Used(model, bound, null)));
        return new PlanUsage(plan.id(), new Used(null, plan.bounds().tokens(), null), models);
    }

    /** What the tasks of one model used; not known where a task's model is not. */
    private static @Nullable Long ofModel(
            final String model, final @Nullable List<TaskRecord> own) {
        if (own == null || own.stream().anyMatch(record -> blank(record.model()))) {
            return null;
        }
        return PlanList.sum(own.stream().filter(each -> model.equals(each.model())).toList());
    }

    private static boolean blank(final @Nullable String model) {
        return model == null || model.isBlank();
    }

    /**
     * Whether every sum is known whole.
     *
     * @return false where Porelo's records or the plan's log leave one open, which may be known at
     *     a later read
     */
    public boolean known() {
        return total.tokens() != null && models.stream().noneMatch(used -> used.tokens() == null);
    }

    /**
     * The bounds reached: the total alone once it is, as it keeps every start, else each model's.
     *
     * @return the bounds reached, none while the plan is under every one
     */
    public List<Used> reached() {
        return total.reached()
                ? List.of(total)
                : models.stream().filter(PlanUsage.Used::reached).toList();
    }

    /**
     * Whether a bound keeps the start of a task.
     *
     * @param model the model the task starts with, or null or blank for its agent's own, which
     *     cannot be told apart from a model at its bound
     * @return whether the plan starts no such task now
     */
    public boolean keeps(final @Nullable String model) {
        return reached().stream()
                .anyMatch(
                        used -> used.model() == null || blank(model) || used.model().equals(model));
    }

    /**
     * Why the plan starts nothing more, or nothing more of a model. The words name the bounds and
     * not the sums, which grow while tasks run, so the reason stays one.
     *
     * @return the reason, or null while no bound is reached
     */
    public @Nullable PlanHeld held() {
        final List<Used> reached = reached();
        return reached.isEmpty()
                ? null
                : new PlanHeld(
                        PlanHeld.Code.PLAN_USAGE_REACHED,
                        reached.stream().map(PlanUsage::words).collect(Collectors.joining(" ")),
                        List.of());
    }

    private static String words(final Used used) {
        final String bound =
                "usage bound of "
                        + used.bound()
                        + " tokens"
                        + (used.model() == null
                                ? ""
                                : " for the model " + Objects.requireNonNull(used.model()));
        return used.tokens() == null
                ? "Porelo does not give every token the plan's tasks used, so the plan's "
                        + bound
                        + " counts as reached."
                : "The plan's " + bound + " is reached.";
    }
}
