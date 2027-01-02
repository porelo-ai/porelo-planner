package org.fuin.porelo.planner.analysis;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** One event of an analysis's journal; a restart replays them in order. */
public sealed interface Event
        permits Event.Made,
                Event.Starting,
                Event.AgentStarted,
                Event.Started,
                Event.ResultTaken,
                Event.Answered,
                Event.QuestionsAnswered,
                Event.Revised,
                Event.BoundReached,
                Event.Saving,
                Event.Settled,
                Event.EndAsked,
                Event.Accepted,
                Event.Stopped,
                Event.Ended {

    /**
     * When it happened.
     *
     * @return the time
     */
    Instant at();

    /**
     * The analysis was made.
     *
     * @param at when
     * @param stories the stories as the board showed them
     * @param seen the versions the person saw
     * @param agents the agents it starts
     * @param chat its chat's name
     * @param extension the key of its extension, or null for loose stories
     * @param order what the order of the run it was made for says, or null for an analysis no run
     *     has
     * @param sized whether its agents give each issue's size and estimate, as an estimation's do
     * @param planned whether its agents give each issue's plan and acceptance, as an analysis's do
     */
    record Made(
            Instant at,
            List<Story> stories,
            Map<String, String> seen,
            List<Agent> agents,
            String chat,
            @Nullable String extension,
            @Nullable Order order,
            boolean sized,
            boolean planned)
            implements Event {

        /** Keeps its lists and map as they are. */
        public Made {
            stories = List.copyOf(stories);
            seen = Map.copyOf(seen);
            agents = List.copyOf(agents);
        }

        /**
         * One made for no run, which gives no sizes.
         *
         * @param at when
         * @param stories the stories as the board showed them
         * @param seen the versions the person saw
         * @param agents the agents it starts
         * @param chat its chat's name
         * @param extension the key of its extension, or null for loose stories
         */
        public Made(
                final Instant at,
                final List<Story> stories,
                final Map<String, String> seen,
                final List<Agent> agents,
                final String chat,
                final @Nullable String extension) {
            this(at, stories, seen, agents, chat, extension, null, false, true);
        }
    }

    /**
     * What the order of a story's run says of its analysis. The analysis reads the issues of its
     * order alone, never the story's others.
     *
     * @param hours how long each start of its agents runs, or null for the work rules' hours
     * @param tokensPerIssue its usage bound per issue, or null for the work rules'
     * @param comment the person's words to every agent, empty for none
     */
    record Order(@Nullable Integer hours, @Nullable Long tokensPerIssue, String comment) {}

    /** Why the agents were started. */
    enum Why {
        /** The analysis's first start. */
        START,
        /** The person extended it after a bound stopped it. */
        EXTEND,
        /** The person analyzed again. */
        AGAIN
    }

    /**
     * One agent of a start is about to be started. Without {@link AgentStarted} of the same key
     * after it, only Porelo knows what became of it.
     *
     * @param at when
     * @param agent the agent's name
     * @param key the key its start goes out with
     */
    record Starting(Instant at, String agent, String key) implements Event {}

    /**
     * What became of one agent's start. Its task counts for the usage from here on, and is owed a
     * stop until the start it belongs to stands.
     *
     * @param at when
     * @param key the key its start went out with
     * @param task its task, or null where none ran
     */
    record AgentStarted(Instant at, String key, @Nullable Task task) implements Event {}

    /**
     * Every agent was started at the current revision, with new bounds.
     *
     * @param at when
     * @param why the start, an extension or an analysis again
     * @param tasks each agent's task, by the agent's name
     * @param end the end time
     * @param bound the usage bound in tokens
     * @param base the usage already spent when these bounds were set, {@link #UNREAD} where it
     *     could not be read
     * @param replaced the running tasks of the start before, stopped at each poll until they stop
     */
    record Started(
            Instant at,
            Why why,
            Map<String, Task> tasks,
            Instant end,
            long bound,
            long base,
            List<Task> replaced)
            implements Event {

        /** The base of a start before which the usage could not be read. */
        public static final long UNREAD = -1;

        /** Keeps its map in the agents' order, and its list. */
        public Started {
            tasks = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(tasks));
            replaced = List.copyOf(replaced);
        }
    }

    /**
     * An agent's newest result was taken. The same one right after with faults takes it back, as
     * its extension's members could not be applied: the agent's earlier result stands again.
     *
     * @param at when
     * @param agent the agent
     * @param content the result file's text
     * @param faults why it was refused; empty when it was read
     */
    record ResultTaken(Instant at, String agent, String content, List<String> faults)
            implements Event {

        /** Keeps its list as it is. */
        public ResultTaken {
            faults = List.copyOf(faults);
        }
    }

    /** The person's answer to a point, or to a question to discuss it. */
    enum Kind {
        /** Accepted. */
        ACCEPTED,
        /** Rejected. */
        REJECTED,
        /** Put into its agent's inbox to discuss. */
        DISCUSSED
    }

    /**
     * The person answered one point, or chose to discuss a question.
     *
     * @param at when
     * @param key the point's or question's key
     * @param kind the answer
     * @param reason why a point was rejected, else null
     * @param revision the revision an accepted change formed, else null
     * @param filed the id of an issue an accepted proposal filed, else null
     * @param point the point as the person answered it, null for a question discussed; an answer
     *     holds only while the agent's newest result gives the point unchanged
     */
    record Answered(
            Instant at,
            String key,
            Kind kind,
            @Nullable String reason,
            @Nullable Integer revision,
            @Nullable String filed,
            Result.@Nullable Point point)
            implements Event {}

    /**
     * The person answered a block of questions.
     *
     * @param at when
     * @param answers the answers
     */
    record QuestionsAnswered(Instant at, List<QuestionAnswer> answers) implements Event {

        /** Keeps its list as it is. */
        public QuestionsAnswered {
            answers = List.copyOf(answers);
        }
    }

    /**
     * A new revision was formed.
     *
     * @param at when
     * @param revision its number
     * @param lines what changed, one line each
     * @param byPerson whether the person's answers made it, so it stands in the change list
     */
    record Revised(Instant at, int revision, List<String> lines, boolean byPerson)
            implements Event {

        /** Keeps its list as it is. */
        public Revised {
            lines = List.copyOf(lines);
        }
    }

    /** Which bound stopped an analysis. */
    enum Bound {
        /** Its end time passed. */
        END_TIME,
        /** Its usage reached its bound. */
        USAGE
    }

    /**
     * A bound was reached and every agent's task was stopped but those whose Stop failed.
     *
     * @param at when
     * @param bound which bound
     * @param usage the usage then
     * @param unstopped the tasks whose Stop failed, stopped again at each poll until they stop
     */
    record BoundReached(Instant at, Bound bound, long usage, List<Task> unstopped)
            implements Event {
        /** Keeps the tasks. */
        public BoundReached {
            unstopped = List.copyOf(unstopped);
        }
    }

    /** The part of an issue a write of a save changes. */
    enum Part {
        /** Its text. */
        TEXT,
        /** Its size and estimate. */
        SIZES,
        /** Its blockers. */
        BLOCKERS,
        /** A new issue. */
        NEW_ISSUE
    }

    /**
     * A write of a save, as it is journaled before it goes out.
     *
     * @param id its own id, by which the board's queue knows it
     * @param part the part it writes
     * @param target the issue it writes, or the point that proposes a new one
     * @param mark a short mark of what it writes, so the same is not written again
     */
    record Sent(String id, Part part, String target, String mark) {}

    /**
     * A point a save writes.
     *
     * @param key the point's key
     * @param point the point
     */
    record Taken(String key, Result.Point point) {}

    /**
     * A save of accepted points goes out.
     *
     * @param at when
     * @param save the save's id
     * @param forming whether its points form a revision, as they do before the acceptance
     * @param writes its writes
     * @param points the points it writes
     */
    record Saving(Instant at, String save, boolean forming, List<Sent> writes, List<Taken> points)
            implements Event {

        /** Keeps its lists as they are. */
        public Saving {
            writes = List.copyOf(writes);
            points = List.copyOf(points);
        }
    }

    /**
     * What became of writes of a save; those held or unknown are asked about again.
     *
     * @param at when
     * @param save the save's id
     * @param outcomes what became of each
     */
    record Settled(Instant at, String save, List<IssueWrites.Outcome> outcomes) implements Event {

        /** Keeps its list as it is. */
        public Settled {
            outcomes = List.copyOf(outcomes);
        }
    }

    /**
     * The analysis's end was asked while points of it were being written or its agents were being
     * started; it is ended after that.
     *
     * @param at when
     */
    record EndAsked(Instant at) implements Event {}

    /**
     * The person accepted the analysis and all of it is written; what is left to do is to move its
     * issues on and to stop its agents.
     *
     * @param at when
     * @param unstopped the tasks still to stop, stopped again at each poll until they stop
     * @param kept the issues whose analysis the person rejected or nobody gave, which stay as they
     *     are
     * @param moves the state each issue it moves goes to, by issue
     */
    record Accepted(Instant at, List<Task> unstopped, List<String> kept, Map<String, String> moves)
            implements Event {
        /** Keeps the tasks, the issues and the moves in their order. */
        public Accepted {
            unstopped = List.copyOf(unstopped);
            kept = List.copyOf(kept);
            moves = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(moves));
        }

        /**
         * With no task left to stop and nothing to move.
         *
         * @param at when
         */
        public Accepted(final Instant at) {
            this(at, List.of(), List.of(), Map.of());
        }
    }

    /**
     * Tasks an analysis no longer needs were stopped.
     *
     * @param at when
     * @param tasks the tasks stopped
     */
    record Stopped(Instant at, List<Task> tasks) implements Event {
        /** Keeps the tasks. */
        public Stopped {
            tasks = List.copyOf(tasks);
        }
    }

    /**
     * The analysis was ended, as a change of its draft's stories ends it; its agents were stopped
     * but those whose Stop failed, and it takes no more answers.
     *
     * @param at when
     * @param unstopped the tasks whose Stop failed, stopped again at each poll until they stop
     */
    record Ended(Instant at, List<Task> unstopped) implements Event {
        /** Keeps the tasks. */
        public Ended {
            unstopped = List.copyOf(unstopped);
        }
    }
}
