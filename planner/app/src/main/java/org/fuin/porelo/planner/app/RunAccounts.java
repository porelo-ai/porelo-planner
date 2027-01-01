package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.core.RunShares;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.RunFigures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Adds what each ended run of a project's tasks took to the issues it worked, whoever started it.
 *
 * <p>An issue keeps what was added to it, so a run read again adds nothing. What is kept here only
 * says how far back Porelo's records are read. A record sums all runs of its task and names the
 * last end alone: where a run ended and the next began while nobody looked, its tokens come with
 * the next run's, and its minutes are not known.
 */
final class RunAccounts {

    private static final Logger LOG = LoggerFactory.getLogger(RunAccounts.class);

    /** How far back a project is read that was never read here, as after the state was lost. */
    static final Duration FIRST = Duration.ofDays(1);

    /** What is read again behind the last end taken, should two ends be recorded out of order. */
    static final Duration AGAIN = Duration.ofMinutes(5);

    /** The board and the saves of a project. */
    interface Target {

        /**
         * The board of a project.
         *
         * @param project the project's name
         * @return the board
         */
        Board board(String project);

        /**
         * Hands a group to the project's saves, which write it in its turn.
         *
         * @param project the project's name
         * @param group the group
         * @throws RuntimeException when it was not taken
         */
        void save(String project, CommandGroup group);
    }

    /** Keeps the time each project's records are read from. */
    interface Since {

        /**
         * The kept times.
         *
         * @return by project
         */
        Map<String, Instant> read();

        /**
         * Keeps the times.
         *
         * @param times by project
         */
        void write(Map<String, Instant> times);
    }

    private final TaskRecords records;

    private final Target target;

    private final Since since;

    private final Clock clock;

    private final Map<String, Instant> from = new HashMap<>();

    /** The runs taken since the planner started, so a pass does not hand them over again. */
    private final Map<String, Set<String>> taken = new HashMap<>();

    /**
     * The accounts over the records given.
     *
     * @param records Porelo's records
     * @param target the boards and their saves
     * @param since keeps how far back to read
     * @param clock the time
     */
    RunAccounts(
            final TaskRecords records, final Target target, final Since since, final Clock clock) {
        this.records = records;
        this.target = target;
        this.since = since;
        this.clock = clock;
        from.putAll(since.read());
    }

    /**
     * Hands every ended run not taken yet to the saves of its project.
     *
     * @param project the project's name
     * @throws RuntimeException when the records or the board cannot be read, or a save is not
     *     taken: the runs not taken are taken by a later pass
     */
    synchronized void pass(final String project) {
        Instant start = from.get(project);
        if (start == null) {
            start = clock.instant().minus(FIRST);
            keep(project, start);
        }
        final Set<String> done = taken.computeIfAbsent(project, name -> new HashSet<>());
        Map<String, String> ids = null;
        Instant last = start;
        for (final TaskRecord record : records.since(project, start)) {
            final Instant ended = record.endedAt();
            if (ended == null) {
                continue;
            }
            final TaskRecord.Runs runs = record.runs();
            final int run = runs == null ? 1 : runs.count();
            final String task = record.task() + ":" + record.startedAt();
            final List<RunShares.Share> shares = RunShares.of(record);
            if (!shares.isEmpty() && !done.contains(task + ":" + run)) {
                if (ids == null) {
                    ids = ids(target.board(project));
                }
                final Long tokens = runs == null ? null : runs.newTokens();
                final List<Command> commands = new ArrayList<>();
                final String group = UUID.randomUUID().toString();
                for (final RunShares.Share share : shares) {
                    final String id = ids.get(share.issue());
                    if (id == null) {
                        // An issue the board does not hold has no fields to add to.
                        continue;
                    }
                    commands.add(
                            new Command.AddFigures(
                                    group + "-" + commands.size(),
                                    id,
                                    new RunFigures(
                                            task,
                                            run,
                                            share.minutes(),
                                            share.from(),
                                            share.to(),
                                            tokens)));
                }
                if (!commands.isEmpty()) {
                    target.save(project, apart(group, commands));
                }
            }
            done.add(task + ":" + run);
            if (ended.isAfter(last)) {
                last = ended;
            }
        }
        final Instant next = last.minus(AGAIN);
        if (next.isAfter(start)) {
            keep(project, next);
        }
    }

    /** A group whose commands stand each alone: one issue's refusal keeps no other's figures. */
    private static CommandGroup apart(final String group, final List<Command> commands) {
        final Map<String, List<String>> none = new HashMap<>();
        commands.forEach(command -> none.put(command.id(), List.of()));
        return new CommandGroup(group, commands).needing(none);
    }

    /** The board's issues by the name a task is started with, in lower case. */
    private static Map<String, String> ids(final Board board) {
        final Map<String, String> ids = new HashMap<>();
        for (final Issue issue : board.issues()) {
            final String mention = issue.mention();
            ids.putIfAbsent(
                    (mention == null ? issue.id() : mention).toLowerCase(Locale.ROOT), issue.id());
        }
        return ids;
    }

    private void keep(final String project, final Instant start) {
        from.put(project, start);
        try {
            since.write(Map.copyOf(from));
        } catch (final RuntimeException failed) {
            // Lost at a stop, it only makes the next start read further back.
            LOG.warn(
                    "How far the tasks of project {} are accounted for could not be kept: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(failed.getMessage())));
        }
    }
}
