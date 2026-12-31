package org.fuin.porelo.planner.analysis;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The whole state of an analysis.
 *
 * @param id its id
 * @param stories its stories, as the board showed them when it was made
 * @param chat its chat's name
 * @param extension the key of its extension, null for loose stories
 * @param revision its current revision
 * @param state where it stands
 * @param stoppedBy the bound that stopped it, or null
 * @param end its end time, null before its start
 * @param hours the time bound in hours of its latest start, Extend or Analyze again, null before
 *     its start
 * @param bound its usage bound in tokens, 0 before its start
 * @param usage the usage counted against the bound at the last poll
 * @param tasksStarted how many tasks it started so far, a start, an Extend and an Analyze again
 *     together
 * @param agents its agents
 * @param points the points of every agent's newest result, with the person's answers
 * @param questions the questions to the person, with the person's answers
 * @param between the open questions between agents
 * @param changes the changes the person's answers made since the analysis started
 * @param waiting why it cannot be accepted yet; empty when it can be
 * @param standing how it stands for the person, or null once accepted or ended
 * @param accepting how far its acceptance is, null while none runs
 * @param movesTo the one state its acceptance moved its issues to; null while it is not accepted,
 *     or where it moved none or to different states
 * @param endable whether the person may end it by itself: it is open, belongs to neither a run nor
 *     an extension, and is neither being accepted nor being ended
 */
public record AnalysisView(
        String id,
        List<Story> stories,
        String chat,
        @Nullable String extension,
        int revision,
        State state,
        Event.@Nullable Bound stoppedBy,
        @Nullable Instant end,
        @Nullable Integer hours,
        long bound,
        long usage,
        int tasksStarted,
        List<AgentView> agents,
        List<PointView> points,
        List<QuestionView> questions,
        List<BetweenView> between,
        List<Change> changes,
        List<String> waiting,
        @Nullable AnalysisStanding standing,
        @Nullable Accepting accepting,
        @Nullable String movesTo,
        boolean endable) {

    /** Keeps its lists as they are. */
    public AnalysisView {
        stories = List.copyOf(stories);
        agents = List.copyOf(agents);
        points = List.copyOf(points);
        questions = List.copyOf(questions);
        between = List.copyOf(between);
        changes = List.copyOf(changes);
        waiting = List.copyOf(waiting);
    }

    /**
     * The same view while points are written or it is accepted, when nobody may end it.
     *
     * @param progress how far the acceptance is, or null for points alone
     * @param to the one state an acceptance that stands moves the issues to, or null
     */
    AnalysisView at(final @Nullable Accepting progress, final @Nullable String to) {
        return new AnalysisView(
                id,
                stories,
                chat,
                extension,
                revision,
                state,
                stoppedBy,
                end,
                hours,
                bound,
                usage,
                tasksStarted,
                agents,
                points,
                questions,
                between,
                changes,
                waiting,
                AnalysisStanding.RUNNING,
                progress,
                to,
                false);
    }

    /**
     * The one state all the moves go to.
     *
     * @param moves the state each issue goes to, by issue
     * @return the state, or null for no move or several states
     */
    public static @Nullable String oneState(final Map<String, String> moves) {
        final Set<String> states = Set.copyOf(moves.values());
        return states.size() == 1 ? states.iterator().next() : null;
    }

    /** A step of an acceptance, in their order. */
    public enum StepName {
        /** All it writes is judged together. */
        CHECK,
        /** The points, the issues' texts and the new issues are written as one save. */
        SAVE,
        /** The issues are moved on. */
        MOVE,
        /** The agents are stopped. */
        STOP
    }

    /**
     * A step of an acceptance with what it does.
     *
     * @param name the step
     * @param points with SAVE, how many points it writes, else null
     * @param issues with SAVE, how many standing issues it writes, with MOVE how many it moves
     * @param newIssues with SAVE, how many new issues it makes, else null
     * @param to with MOVE, the one state the issues go to, null for several
     */
    public record Step(
            StepName name,
            @Nullable Integer points,
            @Nullable Integer issues,
            @Nullable Integer newIssues,
            @Nullable String to) {

        /** A step that counts nothing. */
        Step(final StepName name) {
            this(name, null, null, null, null);
        }
    }

    /**
     * How far an acceptance is.
     *
     * @param steps the steps it has work for, in order
     * @param at the step it is at
     */
    public record Accepting(List<Step> steps, StepName at) {

        /** Keeps its list as it is. */
        public Accepting {
            steps = List.copyOf(steps);
        }
    }

    /** Where an analysis stands. */
    public enum State {
        /** Made; its agents are not started yet. */
        MADE,
        /** Its agents run. */
        RUNNING,
        /** A bound stopped its agents. */
        STOPPED,
        /** The person accepted it. */
        ACCEPTED,
        /** It was ended, as a change of its draft's stories ends it. */
        ENDED
    }

    /** An agent's live state. */
    public enum Live {
        /** Not started yet. */
        WAITING,
        /** It works, or answers another agent; its newest result is not finished or was refused. */
        RUNNING,
        /** It waits for the person's answer. */
        ASKING,
        /** Its newest result is finished and to the current revision, and it runs on. */
        RESULT_GIVEN,
        /** Its newest result is to an older revision. */
        REVISING,
        /** Its task was stopped; until then it stays as it was, also once all is accepted. */
        ENDED
    }

    /**
     * One agent.
     *
     * @param agent the agent as it was made
     * @param task its task, null before its start
     * @param live its live state
     * @param results how many results of it were read
     * @param resultRevision the revision its newest read result is to, or 0
     * @param refused the faults of its newest result when that was refused, else empty
     * @param found why its task's latest take found no usable file, or null
     */
    public record AgentView(
            Agent agent,
            @Nullable Task task,
            Live live,
            int results,
            int resultRevision,
            List<String> refused,
            @Nullable String found) {

        /** Keeps its list as it is. */
        public AgentView {
            refused = List.copyOf(refused);
        }
    }

    /** Where a point or question stands. */
    public enum Standing {
        /** Not answered. */
        OPEN,
        /** Put into its agent's inbox; Accept and Reject stay open. */
        IN_DISCUSSION,
        /** Accepted. */
        ACCEPTED,
        /** Rejected. */
        REJECTED,
        /** A question answered. */
        ANSWERED
    }

    /**
     * One point.
     *
     * @param key its key, which an answer names; it changes with the point's content
     * @param agent the agent that gave it
     * @param task that agent's task, or null
     * @param point the point
     * @param standing where it stands
     * @param reason why it was rejected, or null
     * @param revision the revision an accepted change formed, or null
     * @param filed the issue an accepted new issue was filed as, or null
     */
    public record PointView(
            String key,
            String agent,
            @Nullable Task task,
            Result.Point point,
            Standing standing,
            @Nullable String reason,
            @Nullable Integer revision,
            @Nullable String filed) {}

    /**
     * One question to the person.
     *
     * @param key its key, which an answer names; it changes with the question's content
     * @param agent the agent that asks
     * @param task that agent's task, or null
     * @param question the question
     * @param standing where it stands
     * @param answer the person's answer, or null
     */
    public record QuestionView(
            String key,
            String agent,
            @Nullable Task task,
            Result.Question question,
            Standing standing,
            @Nullable QuestionAnswer answer) {}

    /**
     * An open question between agents.
     *
     * @param key its key
     * @param from the agent that asks
     * @param fromTask that agent's task, or null
     * @param to the agent asked
     * @param toTask that agent's task, or null
     * @param text the question
     */
    public record BetweenView(
            String key,
            String from,
            @Nullable Task fromTask,
            String to,
            @Nullable Task toTask,
            String text) {}

    /**
     * One change the person's answers made.
     *
     * @param revision the revision it formed
     * @param line what changed
     */
    public record Change(int revision, String line) {}
}
