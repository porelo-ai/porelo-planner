package org.fuin.porelo.planner.app;

import java.util.List;
import org.fuin.porelo.planner.core.DraftAnalyses;
import org.fuin.porelo.planner.core.plan.Plan;
import org.jspecify.annotations.Nullable;

/**
 * The analysis module as a project's work run uses it for a plan's draft: the draft's stories are
 * analyzed whole in the plan's chat, the agents' order applies to the draft, and the draft is
 * released only once the person accepted that analysis. The person starts it from the analysis
 * page; nothing here starts an agent. The mock mode serves no analysis and gives none.
 */
final class DraftAnalysesOver implements DraftAnalyses {

    private final AnalysisService analyses;

    private final String project;

    /**
     * Over the project's analyses.
     *
     * @param analyses the analyses
     * @param project the project's checked name
     */
    DraftAnalysesOver(final AnalysisService analyses, final String project) {
        this.analyses = analyses;
        this.project = project;
    }

    @Override
    public @Nullable String made(final Plan draft) {
        return analyses.makeOfDraft(project, draft.id(), DraftAnalyses.stories(draft.scope()));
    }

    @Override
    public @Nullable String of(final String draft) {
        return analyses.analysisOfDraft(project, draft);
    }

    @Override
    public boolean accepted(final String analysis) {
        return analyses.accepted(project, analysis);
    }

    @Override
    public boolean covers(final String analysis, final List<String> stories) {
        return analyses.covers(project, analysis, stories);
    }

    @Override
    public boolean runs() {
        return true;
    }

    @Override
    public void ended(final String draft) {
        final @Nullable String analysis = analyses.analysisOfDraft(project, draft);
        if (analysis != null) {
            analyses.end(project, analysis);
        }
    }
}
