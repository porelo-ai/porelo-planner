package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.Moves;
import org.fuin.porelo.planner.core.NewIdeas;
import org.fuin.porelo.planner.core.NewIssues;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * Keeps the person's assistant from making an issue in a repository no task works in, where nobody
 * could ever start it. Every other caller's issue is left to the checks of its own call.
 */
final class AssistantIssues {

    private AssistantIssues() {}

    /**
     * Refuses a new issue of the assistant where no task works.
     *
     * @param caller who makes it
     * @param board the project's board as read
     * @param repository the repository asked, or null for none, which its own check refuses
     * @throws Moves.Refused {@code IssueNotAllowed} naming the repositories it may lie in
     * @throws Refusal when Porelo's list could not be read, so nobody can say who makes it
     */
    static void check(final Caller caller, final Board board, final @Nullable String repository) {
        if (repository == null || caller.assistant() == Caller.Assistant.NO) {
            return;
        }
        try {
            NewIssues.startable(board, repository);
        } catch (final Moves.Refused refused) {
            if (caller.assistant() == Caller.Assistant.UNREAD) {
                throw Refusal.work(WorkRefusal.tasksUnreadable());
            }
            throw refused;
        }
    }

    /**
     * The faults of a new story's issues by the same rule, each by its field, after those found
     * before.
     *
     * @param caller who makes the story
     * @param board the project's board as read
     * @param idea the story with its issues
     * @param before the faults found before
     * @return the faults
     * @throws Refusal when Porelo's list could not be read, so nobody can say who makes it
     */
    static List<String> faults(
            final Caller caller,
            final Board board,
            final NewIdeas.Idea idea,
            final List<String> before) {
        final List<String> faults = new ArrayList<>(before);
        for (int index = 0; index < idea.issues().size(); index++) {
            final NewIdeas.Issue issue = idea.issues().get(index);
            try {
                check(caller, board, issue == null ? null : issue.repository());
            } catch (final Moves.Refused refused) {
                faults.add("issues[" + index + "].repository: " + refused.getMessage());
            }
        }
        return faults;
    }
}
