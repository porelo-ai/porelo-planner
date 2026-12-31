package org.fuin.porelo.planner.app;

import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.DraftAnalyses;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.store.StoreException;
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
        try {
            return analyses.makeOfDraft(project, draft.id(), DraftAnalyses.stories(draft.scope()));
        } catch (final StoreException | UncheckedIOException | Refusal failed) {
            final @Nullable String reason = reason(failed);
            if (reason == null) {
                throw failed;
            }
            throw new NotMade(reason, failed);
        }
    }

    /** Why a make failed, in words for the person; null where the planner has none for it. */
    private static @Nullable String reason(final RuntimeException failed) {
        return switch (failed) {
            case StoreException unread -> "The project's board could not be read";
            case UncheckedIOException disk ->
                    "The planner could not read or write its analyses on this computer";
            case Refusal refusal
                    when refusal.name().equals("NoStory")
                            && refusal.parameters().get("story") != null ->
                    "The story " + refusal.parameters().get("story") + " is not on the board";
            default -> null;
        };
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
    public Set<String> kept(final String analysis) {
        return analyses.kept(project, analysis);
    }

    @Override
    public List<String> issues(final String analysis) {
        return analyses.issues(project, analysis);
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
