package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.issues.api.command.Command.MoveTo;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.BoardIndex;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;

/**
 * Works out which stories a save leaves with another Status than the board shows for them: each
 * story of which the save moves, makes, adds or takes an issue, derived from its issues as they
 * stand after the whole save. A story off the board, closed, or without an issue that gives it a
 * state is left as it is.
 */
final class StoryStatuses {

    private final Seen seen;

    private final Workflow workflow;

    private final StoryColumns columns;

    private final Board board;

    /** The state each issue the save moves stands in after it. */
    private final Map<String, String> states = new LinkedHashMap<>();

    /** The issues of each story whose list the save sets or takes from, after it. */
    private final Map<String, List<String>> lists = new LinkedHashMap<>();

    /** The states of the issues the save hangs under each story beside those it lists. */
    private final Map<String, List<String>> joined = new LinkedHashMap<>();

    /** The Status or the end the save itself gives a story. */
    private final Map<String, String> own = new LinkedHashMap<>();

    /** The last batch that touches each story, with the command its write is named after. */
    private final Map<String, Host> hosts = new LinkedHashMap<>();

    /** The stories the save makes or finishes making. */
    private final List<Made> made = new ArrayList<>();

    private record Host(int batch, String command) {}

    private record Made(Host host, IssueId story, List<String> issues) {}

    StoryStatuses(
            final Seen seen,
            final Workflow workflow,
            final StoryColumns columns,
            final Board board) {
        this.seen = seen;
        this.workflow = workflow;
        this.columns = columns;
        this.board = board;
    }

    /**
     * Takes a command that is sent.
     *
     * @param batch the place of its batch
     * @param command the command
     * @param writes what it writes at the tracker
     */
    void sent(
            final int batch,
            final Command command,
            final List<org.fuin.porelo.issues.api.command.Command> writes) {
        final Host host = new Host(batch, command.id());
        switch (command) {
            case Command.Write write -> {
                final String target = write.target();
                final String state = write.writes().issues().get(target);
                if (state != null) {
                    moved(host, target, state);
                }
                final String story = write.writes().stories().get(target);
                if (story != null) {
                    own.put(target, story);
                }
            }
            case Command.SaveResult save -> {
                for (final StageResult.Verdict verdict : save.result().verdicts()) {
                    moved(host, save.issue(), verdict.to());
                }
                for (final StageResult.ForIssue given : save.result().issues()) {
                    moved(host, save.issue(), given.to());
                }
            }
            case Command.CreateIssue create -> {
                final String story = create.issue().story();
                final IssueId child = hung(writes);
                if (story != null && child != null) {
                    joins(host, story, column(child, writes));
                }
            }
            case Command.AddUnlisted add -> {
                final Issue held = seen.issue(add.issue());
                final IssueRef parent = held.parent();
                final String story = parent == null ? null : seen.idOf(parent);
                if (story != null && board.story(story).isPresent()) {
                    joins(host, story, column(held.ref(), writes));
                }
            }
            case Command.SetStoryIssues set -> {
                set.issues().forEach(issue -> leaves(host, issue, set.story()));
                lists.put(set.story(), set.issues());
                touched(set.story(), host);
            }
            case Command.CreateIdea create -> {
                final List<String> issues = new ArrayList<>();
                for (final NewIssue issue : create.idea().issues()) {
                    issues.add(
                            Objects.requireNonNullElse(
                                    issue.state(), workflow.states().getFirst()));
                }
                made(host, writes, issues);
            }
            case Command.CreateStory create -> {
                final List<String> existing = create.story().existing();
                existing.forEach(issue -> leaves(host, issue, ""));
                made(host, writes, existing.stream().map(this::standing).toList());
            }
            default -> {
                // Moves, makes and adds no issue of a story.
            }
        }
    }

    /**
     * Answers the writes, by the place of the batch each goes last in.
     *
     * @return the moves of the stories whose Status is another than the save leaves them in
     */
    Map<Integer, List<MoveTo>> moves() {
        final Map<Integer, List<MoveTo>> moves = new LinkedHashMap<>();
        hosts.forEach(
                (story, host) -> {
                    final Issue held = seen.find(story);
                    final String status = held == null ? null : status(story, held);
                    if (held != null && status != null && !status.equals(held.column())) {
                        add(moves, host, held.ref(), status);
                    }
                });
        for (final Made each : made) {
            final String status = derived(each.issues());
            final Issue held =
                    each.story() instanceof IssueRef ref
                            ? seen.issue(Objects.requireNonNull(seen.idOf(ref)))
                            : null;
            if (status != null && (held == null || !status.equals(held.column()))) {
                add(moves, each.host(), each.story(), status);
            }
        }
        return moves;
    }

    private static void add(
            final Map<Integer, List<MoveTo>> moves,
            final Host host,
            final IssueId story,
            final String status) {
        final List<MoveTo> of = moves.computeIfAbsent(host.batch(), none -> new ArrayList<>());
        of.add(new MoveTo(new CommandId(host.command() + "/status" + of.size()), story, status));
    }

    private @Nullable String status(final String story, final Issue held) {
        final String given = own.get(story);
        final boolean open = given == null ? held.open() : !workflow.closed().contains(given);
        if (!open || !held.onBoard()) {
            return null;
        }
        final Set<String> issues =
                new LinkedHashSet<>(
                        lists.getOrDefault(
                                story, board.story(story).map(Story::issues).orElse(List.of())));
        final List<String> all = new ArrayList<>();
        for (final String issue : issues) {
            if (states.containsKey(issue) || board.issue(issue).isPresent()) {
                all.add(standing(issue));
            }
        }
        all.addAll(joined.getOrDefault(story, List.of()));
        return derived(all);
    }

    /** The Status issues in these states give, by the rule the board derives a story by. */
    private @Nullable String derived(final List<String> issues) {
        final List<String> known = issues.stream().filter(workflow.states()::contains).toList();
        if (known.size() < issues.size() && known.stream().allMatch(workflow.closed()::contains)) {
            // An issue outside the workflow counts as open, so its closed ones tell nothing.
            return null;
        }
        return columns.of(known);
    }

    private String standing(final String issue) {
        final String moved = states.get(issue);
        return moved != null
                ? moved
                : board.issue(issue)
                        .map(org.fuin.porelo.planner.store.Issue::state)
                        .orElse(workflow.states().getFirst());
    }

    private void moved(final Host host, final String issue, final String state) {
        states.put(issue, state);
        for (final Story story : BoardIndex.of(board).stories(issue)) {
            // An issue of no story a run is worked under stands for itself.
            if (!story.id().equals(issue)) {
                touched(story.id(), host);
            }
        }
    }

    /** Takes an issue out of every story of the board but the one it joins. */
    private void leaves(final Host host, final String issue, final String into) {
        for (final Story holder : BoardIndex.of(board).stories(issue)) {
            if (!holder.id().equals(into) && !holder.id().equals(issue)) {
                final List<String> left =
                        new ArrayList<>(lists.getOrDefault(holder.id(), holder.issues()));
                left.remove(issue);
                lists.put(holder.id(), left);
                touched(holder.id(), host);
            }
        }
    }

    private void joins(final Host host, final String story, final String state) {
        joined.computeIfAbsent(story, none -> new ArrayList<>()).add(state);
        touched(story, host);
    }

    /** A later batch takes the write, so it goes once as much of the save as can be stands. */
    private void touched(final String story, final Host host) {
        final Host now = hosts.get(story);
        if (now == null || host.batch() >= now.batch()) {
            hosts.put(story, host);
        }
    }

    private void made(
            final Host host,
            final List<org.fuin.porelo.issues.api.command.Command> writes,
            final List<String> issues) {
        for (final org.fuin.porelo.issues.api.command.Command each : writes) {
            if (each instanceof org.fuin.porelo.issues.api.command.Command.SetChildren set) {
                made.add(new Made(host, set.issue(), issues));
            }
        }
    }

    /** The issue a new issue's command hangs under its story, or null when it hangs there. */
    private static @Nullable IssueId hung(
            final List<org.fuin.porelo.issues.api.command.Command> writes) {
        for (final org.fuin.porelo.issues.api.command.Command each : writes) {
            if (each instanceof org.fuin.porelo.issues.api.command.Command.SetChildren set
                    && set.children()
                            instanceof
                            org.fuin.porelo.issues.api.command.Members.Changed<IssueId> changed) {
                return changed.added().getFirst();
            }
        }
        return null;
    }

    /** The column an issue stands in after the writes. */
    private String column(
            final IssueId issue, final List<org.fuin.porelo.issues.api.command.Command> writes) {
        String column =
                issue instanceof IssueRef ref
                        ? seen.issue(Objects.requireNonNull(seen.idOf(ref))).column()
                        : null;
        for (final org.fuin.porelo.issues.api.command.Command each : writes) {
            if (each instanceof MoveTo move && move.issue().equals(issue)) {
                column = move.column();
            }
        }
        return Objects.requireNonNullElse(column, workflow.states().getFirst());
    }
}
