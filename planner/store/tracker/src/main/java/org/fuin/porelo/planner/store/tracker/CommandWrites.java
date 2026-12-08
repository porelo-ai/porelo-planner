package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandShown;
import org.fuin.porelo.planner.store.Dependencies;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemVersions;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.jspecify.annotations.Nullable;

/**
 * What the store does with a command whose item moved since it was judged: done when the item shows
 * every change already, merged onto the item as it stands, or a conflict for the owner account.
 */
final class CommandWrites {

    /** What a window's move reads of its item beyond what it writes. */
    static final Set<Place> MOVE_READS = Set.of(Place.BLOCKERS, Place.PARENT, Place.SUB_ISSUES);

    private CommandWrites() {}

    /** What becomes of a moved command. */
    sealed interface Decision permits Done, Conflict, Rebased {}

    /** Nothing left to write. */
    record Done() implements Decision {}

    /**
     * Nothing written; the owner account decides.
     *
     * @param places the places, by their fixed names
     */
    record Conflict(List<String> places) implements Decision {}

    /**
     * What is left to write, checked against the item as it stands now.
     *
     * @param writes the writes left
     * @param basis the item's version now
     */
    record Rebased(Writes writes, Basis basis) implements Decision {}

    /**
     * The rule a group is judged by: every command's rule, on one read of all their needs. The read
     * walks from every blocker the group plans as well, and each blockers' rule judges the board
     * with the blockers the group's other commands plan laid over it, so a circle closed by the
     * group's own links or by a link made meanwhile through a planned one is seen.
     *
     * @param group the group
     * @return the joined rule
     */
    static Recheck union(final CommandGroup group) {
        final Set<Recheck.Need> needs = new LinkedHashSet<>();
        final Set<String> from = new LinkedHashSet<>();
        final Map<String, List<String>> planned = new LinkedHashMap<>();
        for (final Command command : group.commands()) {
            needs.addAll(command.recheck().needs());
            from.addAll(command.recheck().from());
            if (command instanceof Command.SetBlockers set) {
                planned.put(set.issue(), set.blockedBy());
            }
        }
        if (needs.contains(Recheck.Need.BLOCKERS)) {
            planned.values().forEach(from::addAll);
        }
        return new Recheck(
                needs,
                from,
                dependencies ->
                        group.commands().forEach(command -> judge(command, dependencies, planned)));
    }

    /** Runs a command's rule; a blockers' rule sees the blockers the others plan laid over. */
    private static void judge(
            final Command command,
            final Dependencies dependencies,
            final Map<String, List<String>> planned) {
        final Dependencies seen =
                command instanceof Command.SetBlockers set
                        ? planned(dependencies, others(planned, set.issue()))
                        : dependencies;
        command.recheck().rule().accept(seen);
    }

    /**
     * A blockers' rule that also walks from the blockers planned, so a link made meanwhile from one
     * of them back to the issue is read afresh; any other rule as it is.
     *
     * @param recheck the rule of a write of the issue's blockers
     * @param blockedBy the blockers planned
     * @return the rule, reading from the planned blockers too when it walks blockers
     */
    static Recheck walkingPlanned(final Recheck recheck, final List<String> blockedBy) {
        if (!recheck.needs().contains(Recheck.Need.BLOCKERS) || blockedBy.isEmpty()) {
            return recheck;
        }
        final Set<String> from = new LinkedHashSet<>(recheck.from());
        from.addAll(blockedBy);
        return new Recheck(recheck.needs(), from, recheck.rule());
    }

    /** The planned blockers of every issue but the one given. */
    private static Map<String, List<String>> others(
            final Map<String, List<String>> planned, final String issue) {
        final Map<String, List<String>> others = new LinkedHashMap<>(planned);
        others.remove(issue);
        return others;
    }

    /** The dependencies read, the board showing the planned blockers in place of those held. */
    private static Dependencies planned(
            final Dependencies read, final Map<String, List<String>> planned) {
        if (planned.isEmpty()) {
            return read;
        }
        return new Dependencies() {
            @Override
            public Board board() {
                return withBlockers(read.board(), planned);
            }

            @Override
            public List<Double> ranks(final boolean story, final String priority) {
                return read.ranks(story, priority);
            }

            @Override
            public UnlistedLinks unlisted(final String issue) {
                return read.unlisted(issue);
            }
        };
    }

    /** The board with the issues named holding the blockers given. */
    private static Board withBlockers(final Board board, final Map<String, List<String>> planned) {
        final List<Issue> issues = new ArrayList<>();
        for (final Issue issue : board.issues()) {
            final List<String> blockers = planned.get(issue.id());
            issues.add(
                    blockers == null
                            ? issue
                            : new Issue(
                                    issue.id(),
                                    issue.repository(),
                                    issue.title(),
                                    issue.state(),
                                    issue.size(),
                                    blockers,
                                    issue.parent(),
                                    issue.link(),
                                    issue.text(),
                                    issue.worker(),
                                    issue.risk(),
                                    issue.estimate(),
                                    issue.minutes(),
                                    issue.priority(),
                                    issue.warnings(),
                                    issue.waitsOn(),
                                    issue.version(),
                                    issue.labels(),
                                    issue.stateSince()));
        }
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                issues,
                board.work(),
                board.repositories(),
                board.faults(),
                board.owner(),
                board.unlisted(),
                board.repositoryWarnings());
    }

    /**
     * Decides a write whose item moved since it was judged.
     *
     * @param write the command
     * @param judged the item as it was judged, or null when it is not kept
     * @param now the item as GitHub holds it now
     * @param board the board read now
     * @param workflow the project's workflow
     * @return done, merged, or a conflict
     */
    static Decision decide(
            final Command.Write write,
            final @Nullable ItemView judged,
            final ItemView now,
            final Board board,
            final Workflow workflow) {
        if (CommandShown.shows(write, board) && landed(write, now, workflow)) {
            return new Done();
        }
        if (judged == null) {
            return new Conflict(List.of(Place.Kind.ITEM.name()));
        }
        final MergeTargets targets = targets(write, IssueMapping.isStory(now), workflow);
        return switch (CommandMerge.merge(targets, judged, now, false, workflow)) {
            case CommandMerge.Nothing nothing -> new Done();
            case CommandMerge.Conflict conflict -> new Conflict(names(conflict.places()));
            case CommandMerge.Write rebased ->
                    new Rebased(
                            writes(rebased.rebased(), write),
                            new Basis(Map.of(write.target(), ItemVersions.of(rebased.on()))));
        };
    }

    /**
     * Whether the item as it stands now is where the move's landing says it is left, which the
     * board does not show: reopened, or closed with the reason of its state. A move that kept no
     * landing is judged by the board alone.
     */
    private static boolean landed(
            final Command.Write write, final ItemView now, final Workflow workflow) {
        final String state = write.writes().issues().get(write.target());
        final Writes.Landing landing = write.writes().landings().get(write.target());
        if (state == null || landing == null) {
            return true;
        }
        if (landing.open()) {
            return now.open();
        }
        return !workflow.closed().contains(state)
                || !now.open() && IssueMapping.rejecting(now.stateReason()) == landing.notPlanned();
    }

    /** What a window's write writes of its item, in the merge's terms. */
    static MergeTargets targets(
            final Command.Write write, final boolean story, final Workflow workflow) {
        final String id = write.target();
        final Writes writes = write.writes();
        final String name = story ? writes.stories().get(id) : writes.issues().get(id);
        MergeTargets.State state = null;
        if (name != null) {
            final boolean closed = workflow.closed().contains(name);
            // The first closed state is done; any later one, such as Rejected, is not planned.
            final boolean notPlanned = closed && workflow.closed().indexOf(name) > 0;
            state = new MergeTargets.State(story ? null : name, !closed, notPlanned);
        }
        final Worker worker = writes.workers().get(id);
        return new MergeTargets(
                id,
                story,
                state,
                story ? writes.storyReasons().get(id) : writes.issueReasons().get(id),
                worker == null ? null : worker == Worker.MANUAL ? "Manual" : "Agent",
                writes.priorities().get(id),
                null,
                null,
                Map.of(),
                Set.of(),
                MOVE_READS);
    }

    /** The writes of a merge's targets left, in the command's own words. */
    static Writes writes(final MergeTargets left, final Command.Write write) {
        final String id = write.target();
        final Writes writes = write.writes();
        final Map<String, String> issues = new LinkedHashMap<>();
        final Map<String, String> stories = new LinkedHashMap<>();
        final Map<String, Worker> workers = new LinkedHashMap<>();
        final Map<String, String> priorities = new LinkedHashMap<>();
        final Map<String, Writes.Landing> landings = new LinkedHashMap<>();
        final Map<String, Writes.Reason> issueReasons = new LinkedHashMap<>();
        final Map<String, Writes.Reason> storyReasons = new LinkedHashMap<>();
        if (left.state() != null) {
            if (left.story()) {
                stories.put(id, writes.stories().get(id));
            } else {
                issues.put(id, writes.issues().get(id));
                final Writes.Landing landing = writes.landings().get(id);
                if (landing != null) {
                    landings.put(id, landing);
                }
            }
        }
        final Writes.Reason reason = left.reason();
        if (reason != null) {
            (left.story() ? storyReasons : issueReasons).put(id, reason);
        }
        if (left.worker() != null) {
            workers.put(id, "Manual".equals(left.worker()) ? Worker.MANUAL : Worker.AGENT);
        }
        if (left.priority() != null) {
            priorities.put(id, writes.priorities().get(id));
        }
        return new Writes(
                issues, stories, workers, priorities, issueReasons, storyReasons, landings);
    }

    /** The places by their fixed names; a name that is no plain word is left out of it. */
    static List<String> names(final SortedSet<Place> places) {
        final List<String> names = new ArrayList<>();
        for (final Place place : places) {
            final String named =
                    place.name() == null
                            ? place.kind().name()
                            : place.kind().name() + ":" + place.name();
            names.add(
                    Written.Conflict.PLACE.matcher(named).matches() ? named : place.kind().name());
            if (names.size() == Written.Conflict.MOST) {
                break;
            }
        }
        return names;
    }
}
