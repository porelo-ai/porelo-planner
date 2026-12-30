package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.deputy.AssistantRole;
import org.fuin.porelo.planner.core.deputy.DeputyRole;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.ToolReleases;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * Asks Porelo, before anything is written or started, whether the project releases the tools of the
 * roles the work uses. A role that names no tools is never asked about.
 */
public final class ToolCheck {

    /** Asks nobody, so a role that names tools is refused as not judged. */
    public static final ToolCheck UNASKED =
            new ToolCheck(
                    (project, tools) ->
                            new ToolReleases.Answer.NotJudged(
                                    "This planner cannot ask Porelo for them."));

    private final ToolReleases releases;

    /**
     * Makes the check.
     *
     * @param releases asks Porelo
     */
    public ToolCheck(final ToolReleases releases) {
        this.releases = releases;
    }

    /**
     * Judges the roles of an order: the one its working state's rule offers and those of the
     * readings and reworks that follow it.
     *
     * @param project the project's name
     * @param work the work rules
     * @param to the working state ordered
     * @throws WorkRefusal {@code ToolNotReleased} for the first role whose tools are not released
     *     or were not judged
     */
    public void order(final String project, final Work work, final String to) {
        roles(project, used(work, to));
    }

    /**
     * Judges the roles of the orders a release of a draft makes, and that of the deputy its plan
     * then has, whoever works its issues.
     *
     * @param project the project's name
     * @param work the work rules
     * @param board the board
     * @param scope the draft's issues
     * @throws WorkRefusal {@code ToolNotReleased} as {@link #order}
     */
    public void release(
            final String project, final Work work, final Board board, final Scope scope) {
        final boolean agents =
                scope.issues().stream()
                        .map(entry -> board.issue(entry.issue()).orElse(null))
                        .anyMatch(issue -> issue == null || issue.worker() != Worker.MANUAL);
        if (agents) {
            StoryState.of(board.workflow(), List.of())
                    .ifPresent(state -> order(project, work, state.building()));
        }
        roles(
                project,
                Stream.of(DeputyRole.of(work), AssistantRole.of(work))
                        .filter(Objects::nonNull)
                        .toList());
    }

    /**
     * What Porelo says of the tools of the person's assistant.
     *
     * @param project the project's name
     * @return whether the project releases them all
     */
    public ToolReleases.Answer assistant(final String project) {
        return releases.judged(project, BoardAssistant.TOOLS);
    }

    /**
     * Judges roles, each different one once.
     *
     * @param project the project's name
     * @param roles the roles
     * @throws WorkRefusal {@code ToolNotReleased} as {@link #order}
     */
    public void roles(final String project, final Collection<Role> roles) {
        for (final Role role : new LinkedHashSet<>(roles)) {
            if (role.tools().isEmpty()) {
                continue;
            }
            switch (releases.judged(project, role.tools())) {
                case ToolReleases.Answer.Released released -> {}
                case ToolReleases.Answer.NotReleased(String server, String entry) ->
                        throw WorkRefusal.toolNotReleased(role.name(), server, entry);
                case ToolReleases.Answer.NotJudged(String reason) ->
                        throw WorkRefusal.toolsNotJudged(role.name(), reason);
            }
        }
    }

    /** The roles of a working state's rule and of the readings and reworks it leads to. */
    private static List<Role> used(final Work work, final String to) {
        final List<Role> roles = new ArrayList<>();
        follow(work, to, new HashSet<>(), roles);
        return roles;
    }

    private static void follow(
            final Work work,
            final @Nullable String state,
            final Set<String> seen,
            final List<Role> roles) {
        if (state == null || !seen.add(state)) {
            return;
        }
        final @Nullable WorkRule rule = work.rules().get(state);
        // A story's analysis or estimate starts no task of the rule's role.
        if (rule == null || rule.result() != null && rule.result().stage() == null) {
            return;
        }
        roles.add(rule.role());
        follow(work, rule.then(), seen, roles);
        follow(work, rule.blocked(), seen, roles);
    }
}
