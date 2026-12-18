package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.core.WorkRecordGate;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandQueue;
import org.jspecify.annotations.Nullable;

/**
 * One project's command queue as the registry opens, recovers, resumes and drains it: the command
 * runner over the project's outbox. The registry calls {@link #open} once, before any group is
 * submitted, then {@link #fresh}, {@link #unqueue} and {@link #hold} for a run's groups, then
 * {@link #resumeAside} once the project is given, and {@link #drain} before the project is given
 * anew or forgotten. Each method is the outbox's or the runner's of the same name.
 */
interface ProjectQueue extends CommandQueue {

    /**
     * Opens the project's outbox and settles every command a stopped planner left begun, reading
     * the items they name only when one was.
     *
     * @param board reads the items named afresh from the tracker, by their ids
     * @return each command settled, by id, with the state it took
     */
    Map<String, CommandOutbox.State> open(Function<Set<String>, Board> board);

    /**
     * Answers every group the outbox holds not written whole.
     *
     * @return the groups, each with all of its commands
     */
    List<CommandOutbox.Group> pending();

    /**
     * Tells whether none of a group's commands was begun, in this run or before.
     *
     * @param group the group's id
     * @return true when every command waits and none was begun before
     */
    boolean fresh(String group);

    /**
     * Removes a group none of whose commands was begun.
     *
     * @param group the group's id
     */
    void unqueue(String group);

    /**
     * Holds a group for the owner account: each command of it waiting or begun is held; those done
     * stay done, and one held already stays as it is.
     *
     * @param group the group's id
     * @param why why it is held
     */
    void hold(String group, Throwable why);

    /**
     * Takes a group into the outbox and hands it to the project's worker, which writes it after
     * every group queued before it; nothing of it is sent on the caller's thread.
     *
     * @param group the group
     * @return null: the group waits its turn
     */
    @Override
    org.fuin.porelo.planner.store.@Nullable CommandOutcome queue(CommandGroup group);

    /**
     * Runs the groups left waiting at open on one thread of their own, each under the work record's
     * lock once no save in flight writes or owns one of its targets, as {@link
     * WorkRecordGate#aloneAfter} takes it: a resumed group never writes between the stages of a
     * move that holds the lock, and waits for a stage result's save. A group whose wait ends busy
     * is logged and stays waiting for the next open.
     *
     * <p>Once they ran, it starts the project's worker on a thread of its own and ends: the worker
     * runs each group {@link #queue} takes, in the order taken, the same way, until {@link #drain}.
     *
     * @param work the project's work, whose record's lock each group is run under
     * @return the thread that runs the groups left waiting, which ends once they ran
     */
    Thread resumeAside(WorkRun work);

    /**
     * Begins no other group: one waiting, or queued from now on, stays in the outbox for the next
     * open, and a save on the call that waits for its turn is told at once that it was not sent.
     * What runs ends as ever. It waits for nothing; {@link #drain} follows it.
     */
    void takeNoMore();

    /**
     * Refuses every new group, waits for the groups under way and the resumed ones to end, then
     * closes the outbox, even after the time given.
     *
     * @param within the most time to wait
     * @return true when every group under way ended in time; false leaves a command at the store,
     *     which a later drain waits for again
     */
    boolean drain(Duration within);

    /**
     * Answers the saves the outbox keeps for the owner account, a run's refused event saved again
     * through the given runs.
     *
     * @param runs the project's runs, which save a refused event again
     * @return the held saves
     */
    HeldSaves held(RefusedEventResave runs);
}
