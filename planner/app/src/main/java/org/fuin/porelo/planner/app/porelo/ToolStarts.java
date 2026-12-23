package org.fuin.porelo.planner.app.porelo;

import java.util.List;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.jspecify.annotations.Nullable;

/**
 * Starts that send a task whose role names tools only to a Porelo that judges them: an older one
 * would drop them and give the task everything the project releases.
 */
public final class ToolStarts implements PoreloStarts {

    private final PoreloStarts starts;

    private final ToolSupport support;

    /**
     * Guards starts.
     *
     * @param starts makes each start
     * @param support says whether Porelo judges tools
     */
    public ToolStarts(final PoreloStarts starts, final ToolSupport support) {
        this.starts = starts;
        this.support = support;
    }

    @Override
    public Outcome start(final Offer offer) {
        final @Nullable Role role = offer.order().role();
        if (role != null && !role.tools().isEmpty()) {
            final @Nullable String lacking;
            try {
                lacking = support.lacking();
            } catch (final TaskRecords.Unanswered unknown) {
                // Nothing was sent; the offer is tried again as after any start without an answer.
                return new Outcome.NoAnswer();
            }
            if (lacking != null) {
                final WorkRefusal refused = WorkRefusal.toolsNotJudged(role.name(), lacking);
                return new Outcome.Refused(
                        new Refusal.Other(
                                refused.name(),
                                List.of(new Parameter("role", role.name())),
                                String.valueOf(refused.getMessage())));
            }
        }
        return starts.start(offer);
    }

    @Override
    public UsedKey usedKey(
            final String project, final String key, final Refusal.CallerKeyUsed used) {
        return starts.usedKey(project, key, used);
    }
}
