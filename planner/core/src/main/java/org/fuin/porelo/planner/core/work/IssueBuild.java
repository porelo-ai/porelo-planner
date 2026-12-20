package org.fuin.porelo.planner.core.work;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.RunPlace;
import org.jspecify.annotations.Nullable;

/**
 * The last build of an issue, kept for the issue whatever becomes of the run that offered it: the
 * task a rework goes on in while the pull request holding its work is not merged.
 *
 * @param offer the offer that built it last
 * @param task the task's name within its project, as Start took it, never its container
 * @param repository the repository the task works in
 * @param landed where the task's work landed, every commit of each branch in the order it landed,
 *     as Porelo named it; empty while none did
 * @param pullRequest the address of the pull request holding the work, or null while Porelo named
 *     none
 * @param anew whether the person decided to start anew where that pull request is closed or cannot
 *     be told; the next build replaces it
 */
public record IssueBuild(
        String offer,
        String task,
        String repository,
        List<NextStep.Landing> landed,
        @Nullable String pullRequest,
        boolean anew) {

    /** Refuses an offer that is no offer's id, a task that is no task's name and no address. */
    public IssueBuild {
        Objects.requireNonNull(repository, "repository");
        landed = List.copyOf(landed);
        if (!UUID.fromString(offer).toString().equals(offer)) {
            throw new IllegalArgumentException("An issue's build names no offer");
        }
        // Each refuses what Start would not take.
        RunPlace.gate(null, task);
        if (pullRequest != null) {
            new RunPlace(null, pullRequest, null);
        }
    }

    /**
     * The build going on in the same task: its pull request stays, and so does every earlier
     * landing, since Porelo goes on listing it for the task.
     *
     * @param by the offer that went on in the task
     * @param more where that offer's work landed
     * @return the build
     */
    public IssueBuild goneOn(final String by, final List<NextStep.Landing> more) {
        final Set<NextStep.Landing> all = new LinkedHashSet<>(landed);
        all.addAll(more);
        return new IssueBuild(by, task, repository, List.copyOf(all), pullRequest, false);
    }

    /**
     * The build with the address of the pull request holding its work.
     *
     * @param address the address Porelo named
     * @return the build
     */
    public IssueBuild at(final String address) {
        return new IssueBuild(offer, task, repository, landed, address, anew);
    }

    /**
     * The build after the person decided to start anew.
     *
     * @return the build
     */
    public IssueBuild leftBehind() {
        return new IssueBuild(offer, task, repository, landed, pullRequest, true);
    }
}
