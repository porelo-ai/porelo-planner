package org.fuin.porelo.planner.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.DraftCheck;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.jspecify.annotations.Nullable;

/**
 * Makes the analyses a project's drafts lack, one at a time, and keeps in memory why the last make
 * of a draft failed, until one is made or the draft ends.
 */
final class DraftMakes {

    /** What the person reads of a failure the module gave no words for; the log has its text. */
    private static final String FAILED = "The planner failed to make it, and its log says why";

    private final Supplier<DraftAnalyses> analyses;
    private final ProjectRules rules;
    private final Consumer<String> told;

    /** Why the last make of a draft failed, by the draft's id. */
    private final Map<String, String> reasons = new ConcurrentHashMap<>();

    /**
     * Held while an analysis is made. A lock of its own: the module takes its lock first and the
     * record's second, so no make may run while the record's is held.
     */
    private final Object making = new Object();

    DraftMakes(
            final Supplier<DraftAnalyses> analyses,
            final ProjectRules rules,
            final Consumer<String> told) {
        this.analyses = analyses;
        this.rules = rules;
        this.told = told;
    }

    /**
     * Makes the draft's analysis where the work rules ask for one and none of its stories as they
     * are now stands; one of other stories is ended, also where the draft holds no story any more.
     * A failure is told and kept as the reason. A plan that is no draft gets none.
     *
     * @param plans the draft's operations
     */
    void make(final Plans plans) {
        if (!lacking(plans.recorded())) {
            return;
        }
        final String id = plans.id();
        synchronized (making) {
            // Read again: it may have been analyzed, changed or deleted while this call waited.
            final @Nullable Plan draft = plans.recorded();
            if (draft == null || !lacking(draft)) {
                return;
            }
            try {
                if (PlanChat.name(id) == null) {
                    throw new DraftAnalyses.NotMade(
                            "The plan's id gives no chat name Porelo takes", null);
                }
                analyses.get().made(draft);
                reasons.remove(id);
            } catch (final RuntimeException failed) {
                reasons.put(
                        id, failed instanceof DraftAnalyses.NotMade not ? not.reason() : FAILED);
                told.accept("The analysis of the draft " + id + " was not made: " + causes(failed));
            }
            final @Nullable Plan after = plans.recorded();
            if (after == null || after.state() == PlanState.ENDED) {
                // Deleted meanwhile, when its deletion found no analysis to end yet.
                ended(id);
            }
        }
    }

    /**
     * Ends a deleted draft's analysis; a failure is told, and the draft stays deleted.
     *
     * @param draft the draft's id
     */
    void ended(final String draft) {
        forget(draft);
        final DraftAnalyses module = analyses.get();
        if (!module.runs()) {
            return;
        }
        try {
            module.ended(draft);
        } catch (final RuntimeException failed) {
            told.accept(
                    "The analysis of the deleted draft "
                            + draft
                            + " was not ended: "
                            + failed.getMessage());
        }
    }

    /**
     * Forgets why no analysis of the draft could be made, once it is a draft no more.
     *
     * @param draft the draft's id
     */
    void forget(final String draft) {
        reasons.remove(draft);
    }

    /**
     * The draft's checks with its analysis's last, as {@link DraftAnalyses#checked} gives them.
     *
     * @param checks the draft's other checks
     * @param draft the draft
     * @return the checks
     */
    List<DraftCheck.Check> checked(final List<DraftCheck.Check> checks, final Plan draft) {
        return DraftAnalyses.checked(
                checks, draft, rules.current(), analyses.get(), reasons.get(draft.id()));
    }

    /** Whether the rules ask for an analysis and what stands is not one of the draft's stories. */
    private boolean lacking(final @Nullable Plan draft) {
        final DraftAnalyses module = analyses.get();
        if (draft == null
                || draft.state() != PlanState.DRAFT
                || !module.runs()
                || !DraftAnalyses.asked(rules.current())) {
            return false;
        }
        final List<String> stories = DraftAnalyses.stories(draft.scope());
        return stories.isEmpty()
                ? module.of(draft.id()) != null
                : DraftAnalyses.covering(draft, module) == null;
    }

    /** The failure with each of its causes, for the log. */
    private static String causes(final Throwable failed) {
        final StringBuilder text = new StringBuilder(failed.toString());
        // Bounded, as a chain of causes may close a circle.
        @Nullable Throwable cause = failed.getCause();
        for (int left = 8; cause != null && left > 0; left--) {
            text.append("; caused by ").append(cause);
            cause = cause.getCause();
        }
        return text.toString();
    }
}
