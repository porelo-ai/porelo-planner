package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.analysis.Open;
import org.fuin.porelo.planner.analysis.Proposed;
import org.fuin.porelo.planner.core.AnalysisChoices;
import org.fuin.porelo.planner.core.StoryAnalyses;
import org.jspecify.annotations.Nullable;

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
    public Proposal proposed(final String story, final List<String> issues) {
        final Proposed proposed = analyses.proposedOfRun(project, story, issues);
        return new Proposal(
                proposed.agents().stream()
                        .map(
                                agent ->
                                        new Agent(
                                                agent.name(),
                                                agent.kind()
                                                        == org.fuin.porelo.planner.analysis.Agent
                                                                .Kind.REVIEWER,
                                                agent.repositories(),
                                                agent.wholeProject(),
                                                agent.agent(),
                                                agent.model(),
                                                agent.effort(),
                                                proposed.offered(agent).stream()
                                                        .map(
                                                                offer ->
                                                                        new Offered(
                                                                                offer.agent(),
                                                                                offer.model()))
                                                        .toList()))
                        .toList(),
                proposed.hours(),
                proposed.tokensPerIssue());
    }

    @Override
    public String checked(
            final String story,
            final List<String> issues,
            final @Nullable AnalysisChoices choices) {
        return analyses.checkedOfRun(project, story, issues, chosen(choices));
    }

    @Override
    public void make(
            final String id,
            final String story,
            final List<String> issues,
            final @Nullable AnalysisChoices choices,
            final String comment,
            final boolean sized) {
        analyses.makeOfRun(project, id, story, issues, chosen(choices), comment, sized);
    }

    private static org.fuin.porelo.planner.analysis.@Nullable Choices chosen(
            final @Nullable AnalysisChoices choices) {
        return choices == null
                ? null
                : new org.fuin.porelo.planner.analysis.Choices(
                        choices.agents().stream()
                                .map(
                                        agent ->
                                                new org.fuin.porelo.planner.analysis.Choices.Choice(
                                                        agent.name(),
                                                        agent.agent(),
                                                        agent.model(),
                                                        agent.effort()))
                                .toList(),
                        // Outside the bounds either way, which the module refuses.
                        Math.clamp(choices.hours(), 0, Integer.MAX_VALUE),
                        choices.tokensPerIssue());
    }

    @Override
    public State state(final String id) {
        return analyses.stateOfRun(project, id);
    }

    @Override
    public Set<String> ofRuns() {
        return analyses.open(project).stream()
                .filter(Open::ofRun)
                .map(Open::id)
                .collect(Collectors.toUnmodifiableSet());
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
