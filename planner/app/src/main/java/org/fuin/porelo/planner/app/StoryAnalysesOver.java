package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.StoryAnalyses;

/**
 * The analysis module as a project's work run uses it for one story: a working state whose rule
 * asks for the story's analysis or estimate makes an analysis of that story alone, with no order,
 * and asks whether the person accepted it. A refusal comes out as makeAnalysis answers it.
 */
final class StoryAnalysesOver implements StoryAnalyses {

    private final AnalysisService analyses;

    private final String project;

    /**
     * Over the project's analyses.
     *
     * @param analyses the analyses
     * @param project the project's checked name
     */
    StoryAnalysesOver(final AnalysisService analyses, final String project) {
        this.analyses = analyses;
        this.project = project;
    }

    @Override
    public String make(
            final String story, final List<String> issues, final Map<String, String> seen) {
        return analyses.makeOfStory(project, story, seen);
    }

    @Override
    public boolean accepted(final String id) {
        return analyses.accepted(project, id);
    }

    @Override
    public Set<String> kept(final String id) {
        return analyses.kept(project, id);
    }

    @Override
    public void end(final String id) {
        analyses.end(project, id);
    }
}
