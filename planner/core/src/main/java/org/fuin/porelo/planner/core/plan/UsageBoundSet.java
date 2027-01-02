package org.fuin.porelo.planner.core.plan;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskTokens;
import org.jspecify.annotations.Nullable;

/**
 * When the person last set a running plan's usage bound, which lets the plan go on past tasks whose
 * every request went without a count, as where their model refused them all: such a request never
 * gets a count, so the plan's sum would stay unknown for good.
 *
 * @param at when it was set
 * @param again the names of the tasks that went on in a later start of the plan, which count
 */
public record UsageBoundSet(Instant at, Set<String> again) {

    /** Keeps the names. */
    public UsageBoundSet {
        again = Set.copyOf(again);
    }

    /**
     * Whether an event is the person's who set a usage bound, the plan's or a model's.
     *
     * @param event the event
     * @return whether it sets one
     */
    public static boolean sets(final PlanEvent event) {
        if (event.kind() != EventKind.INPUT_CHANGED || event.maker().kind() != Maker.Kind.PERSON) {
            return false;
        }
        final InputsChange change = InputsChange.read(event.change());
        return change.tokens() != null || change.perModel() != null;
    }

    /**
     * The task records as the plan counts them: one started before the bound was set, of whose
     * requests none was counted, counts none of them.
     *
     * @param set when the person last set the bound, or null where they never did
     * @param records the records, or null where they are not known
     * @return the records, or null where they are not known
     */
    public static @Nullable List<TaskRecord> counted(
            final @Nullable UsageBoundSet set, final @Nullable List<TaskRecord> records) {
        return set == null || records == null
                ? records
                : records.stream()
                        .map(each -> set.passes(each) ? each.withTokens(NOTHING) : each)
                        .toList();
    }

    private static final TaskTokens NOTHING = new TaskTokens(0, 0, 0);

    private boolean passes(final TaskRecord record) {
        final TaskTokens tokens = record.tokens();
        return tokens != null
                && tokens.tokens() == 0
                && tokens.uncounted() >= tokens.requests()
                && record.startedAt().isBefore(at)
                && !again.contains(record.name());
    }
}
