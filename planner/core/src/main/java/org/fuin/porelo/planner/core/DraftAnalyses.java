package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.core.plan.DraftCheck;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.Scope;
import org.jspecify.annotations.Nullable;

/**
 * The analysis module as the planner runs it for a plan's draft: where the work rules ask for an
 * analysis, the draft's stories are analyzed whole, its agents set the draft's order, and the draft
 * is released only once the person accepted that analysis.
 */
public interface DraftAnalyses {

    /** No analysis module: a draft has no analysis, and a release waits for none. */
    DraftAnalyses NONE =
            new DraftAnalyses() {
                @Override
                public @Nullable String made(final Plan draft) {
                    return null;
                }

                @Override
                public @Nullable String of(final String draft) {
                    return null;
                }

                @Override
                public boolean accepted(final String analysis) {
                    return false;
                }

                @Override
                public boolean covers(final String analysis, final List<String> stories) {
                    return false;
                }

                @Override
                public boolean runs() {
                    return false;
                }

                @Override
                public void ended(final String draft) {
                    // No analysis was made.
                }
            };

    /**
     * Makes the draft's analysis where it has none of its stories: an analysis of other stories is
     * ended first, its agents stopped, also an accepted one. A draft of issues of no story alone
     * has none, and the one it had is ended.
     *
     * @param draft the draft as it stands now
     * @return the analysis's id, or null where the draft holds no story
     * @throws WorkRefusal {@code InvalidSettings} where the draft's id gives no chat name Porelo
     *     takes
     */
    @Nullable String made(Plan draft);

    /**
     * The draft's analysis that stands, not ended.
     *
     * @param draft the draft's id
     * @return the analysis's id, or null for none
     */
    @Nullable String of(String draft);

    /**
     * Whether the person accepted the analysis.
     *
     * @param analysis the analysis's id
     * @return true once accepted
     */
    boolean accepted(String analysis);

    /**
     * Whether the analysis analyzes exactly these stories, in any order, so a draft whose stories
     * changed since is not taken as analyzed by it, and one its agents reordered still is.
     *
     * @param analysis the analysis's id
     * @param stories the draft's stories
     * @return true where it analyzes those stories and no others
     */
    boolean covers(String analysis, List<String> stories);

    /**
     * Whether this planner runs the analysis module at all.
     *
     * @return false for {@link #NONE}
     */
    boolean runs();

    /**
     * Ends the analysis of a draft that was deleted: its agents stop, and it takes no more answers.
     *
     * @param draft the draft's id
     */
    void ended(String draft);

    /**
     * Whether the work rules ask for an analysis: a working state's rule asks for a story's
     * analysis or estimate.
     *
     * @param work the work rules
     * @return true where one does
     */
    static boolean asked(final Work work) {
        return work.rules().values().stream().anyMatch(StoryAnalyses::asks);
    }

    /**
     * The draft's stories, each once, in the draft's order.
     *
     * @param scope the draft's scope
     * @return the stories' ids
     */
    static List<String> stories(final Scope scope) {
        final Set<String> stories = new LinkedHashSet<>();
        for (final Scope.Entry entry : scope.issues()) {
            final @Nullable String story = entry.story();
            if (story != null) {
                stories.add(story);
            }
        }
        return new ArrayList<>(stories);
    }

    /**
     * Whether the draft is analyzed: the module runs, the work rules ask for an analysis and the
     * draft holds a story.
     *
     * @param draft the draft
     * @param work the work rules
     * @param analyses the module
     * @return true where the draft has its analysis
     */
    static boolean analyzed(final Plan draft, final Work work, final DraftAnalyses analyses) {
        return analyses.runs() && asked(work) && !stories(draft.scope()).isEmpty();
    }

    /**
     * The draft's checks with its analysis's: ANALYSIS_NOT_ACCEPTED last, on its first issue, while
     * the draft is analyzed and its analysis is not accepted.
     *
     * @param checks the draft's other checks
     * @param draft the draft
     * @param work the work rules
     * @param analyses the module
     * @return the checks
     */
    static List<DraftCheck.Check> checked(
            final List<DraftCheck.Check> checks,
            final Plan draft,
            final Work work,
            final DraftAnalyses analyses) {
        if (!analyzed(draft, work, analyses)) {
            return checks;
        }
        final @Nullable String analysis = analyses.of(draft.id());
        if (analysis != null
                && analyses.covers(analysis, stories(draft.scope()))
                && analyses.accepted(analysis)) {
            return checks;
        }
        final List<DraftCheck.Check> all = new ArrayList<>(checks);
        all.add(
                new DraftCheck.Check(
                        DraftCheck.Kind.ANALYSIS_NOT_ACCEPTED,
                        draft.scope().issues().getFirst().issue(),
                        analysis,
                        List.of()));
        return all;
    }
}
