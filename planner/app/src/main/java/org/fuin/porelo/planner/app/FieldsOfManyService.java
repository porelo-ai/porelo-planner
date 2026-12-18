package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.app.answers.BatchSaved;
import org.fuin.porelo.planner.app.answers.ItemResult;
import org.fuin.porelo.planner.core.FieldsOfMany;
import org.fuin.porelo.planner.core.MovePreview;
import org.fuin.porelo.planner.core.StoryRules;
import org.fuin.porelo.planner.core.WorkRecordGate;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Sets the priority, size or story of many issues and the priority of many stories in one save, a
 * whole use case: the project's lock, the core's judgment of each item by the rules its call alone
 * keeps, the store's write of what stands as one group of commands and the windows told of it. It
 * knows no HTTP; every refusal is the core's or the store's.
 */
@Service
public class FieldsOfManyService {

    private static final Logger LOG = LoggerFactory.getLogger(FieldsOfManyService.class);

    private final Projects projects;

    private final ChangesRegistry changes;

    private final CommandQueues queues;

    private final BoardService.ItemProblems items;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a save
     * @param queues gives each project's saves the queue that writes their commands
     * @param items answers a refused item as its call alone would
     */
    @Autowired
    public FieldsOfManyService(
            final Projects projects,
            final ChangesRegistry changes,
            final CommandQueues queues,
            final BoardService.ItemProblems items) {
        this.projects = projects;
        this.changes = changes;
        this.queues = queues;
        this.items = items;
    }

    /**
     * Sets the fields of many issues and the priorities of many stories in one command group: each
     * item is judged, each the rules refuse is dropped with its refusal, and the rest is written
     * one command per write against the board that was judged. A board changed between the judging
     * and the save is judged again once; a refusal after some commands stood answers PartlySaved.
     *
     * @param name the project's checked name
     * @param issues the issues' fields asked for
     * @param stories the stories' priorities asked for
     * @return the revision after the call and what became of each item
     */
    public BatchSaved setFieldsOfMany(
            final String name,
            final List<FieldsOfMany.IssueAsk> issues,
            final List<FieldsOfMany.StoryAsk> stories) {
        final Projects.Given given = projects.given(name);
        try {
            return given.work()
                    .gate()
                    .inTurn(
                            board -> names(board, issues, stories),
                            gate ->
                                    issues.stream().anyMatch(ask -> ask.story() != null)
                                            ? joining(gate, name, given.store(), issues, stories)
                                            : gate.free(
                                                    () ->
                                                            saved(
                                                                    name,
                                                                    given.store(),
                                                                    issues,
                                                                    stories,
                                                                    (of, held) -> List.of())));
        } catch (final UnsupportedOperationException e) {
            throw WorkRefusal.notOffered(
                    name, "This planner does not set the fields of many issues.");
        } finally {
            changes.saved(name);
        }
    }

    /** A call that puts issues into stories is judged beside the runs, under the record's lock. */
    private BatchSaved joining(
            final WorkRecordGate gate,
            final String name,
            final PlanningStore store,
            final List<FieldsOfMany.IssueAsk> issues,
            final List<FieldsOfMany.StoryAsk> stories) {
        return gate.movingIssuesBeside(
                board ->
                        new WorkRecordGate.Items(
                                issuesOf(board, issues, stories),
                                storiesOf(board, issues, stories)),
                (running, runs) -> saved(name, store, issues, stories, running));
    }

    /** What the call may write: the issues and stories asked, joined and raised. */
    private static SaveOrder.Names names(
            final Board board,
            final List<FieldsOfMany.IssueAsk> issues,
            final List<FieldsOfMany.StoryAsk> stories) {
        final Set<String> written = new LinkedHashSet<>(storiesOf(board, issues, stories));
        issues.forEach(ask -> written.add(ask.issue()));
        return SaveNames.items(board, written);
    }

    /**
     * The issues a save in flight must not write while the call writes: every issue asked and every
     * issue of a story asked with its sub-issues at any depth, since a stage result's save is
     * matched through its issues.
     */
    private static Set<String> issuesOf(
            final Board board,
            final List<FieldsOfMany.IssueAsk> issues,
            final List<FieldsOfMany.StoryAsk> stories) {
        final Set<String> items = new LinkedHashSet<>();
        issues.forEach(ask -> items.add(ask.issue()));
        for (final FieldsOfMany.StoryAsk ask : stories) {
            items.addAll(StoryRules.issuesOf(board, ask.story()));
        }
        return items;
    }

    /**
     * The stories a save in flight must not write while the call writes: every story asked, each
     * story an issue joins and the stories that hold the asked issues now, through a parent at any
     * depth too, which a raised priority or a change of membership writes.
     */
    private static Set<String> storiesOf(
            final Board board,
            final List<FieldsOfMany.IssueAsk> issues,
            final List<FieldsOfMany.StoryAsk> stories) {
        final Set<String> items = new LinkedHashSet<>();
        stories.forEach(ask -> items.add(ask.story()));
        for (final FieldsOfMany.IssueAsk ask : issues) {
            final @Nullable String joined = ask.story();
            if (joined != null) {
                items.add(joined);
            }
        }
        items.addAll(
                StoryRules.holding(
                        board,
                        issues.stream()
                                .map(FieldsOfMany.IssueAsk::issue)
                                .collect(Collectors.toSet())));
        return items;
    }

    /** Judges and saves the call, judging it again once on the board a change left. */
    private BatchSaved saved(
            final String name,
            final PlanningStore store,
            final List<FieldsOfMany.IssueAsk> issues,
            final List<FieldsOfMany.StoryAsk> stories,
            final MovePreview.Running running) {
        Board board = store.board();
        for (int attempt = 0; ; attempt++) {
            final FieldsOfMany.Judged judged = FieldsOfMany.judge(board, issues, stories, running);
            if (judged.steps().isEmpty()) {
                // Nothing changes, so no repository is locked or asked.
                return answer(board, board, judged, true);
            }
            try {
                final CommandQueue queue = queues.queue(name, store);
                final CommandGroup group = group(board, judged.steps());
                final org.fuin.porelo.planner.store.CommandOutcome outcome = queue.submit(group);
                if (attempt == 0) {
                    // Judged again when refused as changed: its group is given up, not held.
                    BoardSaves.givenUpWhenChanged(queue, group.id(), outcome, false);
                }
                final org.fuin.porelo.planner.store.CommandOutcome.Done done =
                        CommandGroups.done(outcome, store);
                final @Nullable Board read = done.board();
                final Board saved = read == null ? store.board() : read;
                LOG.info(
                        "Set fields of {} items of project {} as revision {}",
                        judged.steps().size(),
                        LogText.of(name),
                        LogText.of(saved.revision().value()));
                return answer(board, saved, judged, read != null);
            } catch (final StoreException.Changed changed) {
                if (attempt > 0) {
                    throw changed;
                }
            }
            board = store.board();
        }
    }

    /**
     * One command per step, each judged on the versions the board holds of its targets. An issue's
     * fields are written before the story lists, which are judged on each issue they gain: the
     * queue then judges a list on the version the issue's own write left, while a field write after
     * the list would be judged on the version from before the list moved the issue's parent.
     */
    private static CommandGroup group(final Board board, final List<FieldsOfMany.Step> steps) {
        final Basis all = Basis.of(board);
        final String group = UUID.randomUUID().toString();
        final List<Command> commands = new ArrayList<>();
        final List<FieldsOfMany.Step> ordered = new ArrayList<>();
        steps.stream().filter(FieldsOfMany.SetIssue.class::isInstance).forEach(ordered::add);
        steps.stream()
                .filter(step -> !(step instanceof FieldsOfMany.SetIssue))
                .forEach(ordered::add);
        for (final FieldsOfMany.Step step : ordered) {
            final String id = group + "/" + commands.size();
            final Basis basis = only(all, step.targets());
            commands.add(
                    switch (step) {
                        case FieldsOfMany.Members members ->
                                new Command.SetStoryIssues(
                                        id,
                                        members.story(),
                                        members.issues(),
                                        basis,
                                        Recheck.none());
                        case FieldsOfMany.Priority priority ->
                                new Command.Write(
                                        id,
                                        priority.story(),
                                        new Writes(
                                                Map.of(),
                                                Map.of(),
                                                Map.of(),
                                                Map.of(priority.story(), priority.priority())),
                                        basis,
                                        Recheck.none());
                        case FieldsOfMany.SetIssue set ->
                                new Command.SetFields(
                                        id, set.issue(), set.fields(), basis, Recheck.none());
                    });
        }
        return new CommandGroup(group, commands);
    }

    private static Basis only(final Basis all, final Set<String> targets) {
        return new Basis(
                all.items().entrySet().stream()
                        .filter(item -> targets.contains(item.getKey()))
                        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    /**
     * Includes membership targets and raised stories beside the items the caller named. The call
     * names no versions seen, so a story that holds a written issue and is no target is left out.
     */
    private BatchSaved answer(
            final Board before,
            final Board after,
            final FieldsOfMany.Judged judged,
            final boolean known) {
        final Set<String> targets = new java.util.LinkedHashSet<>();
        judged.steps().forEach(step -> targets.addAll(step.targets()));
        judged.items().stream()
                .filter(item -> item.refusal() == null)
                .forEach(item -> targets.add(item.item()));
        final Map<String, String> versions =
                known ? WrittenVersions.of(before, after, targets, Basis.none()) : Map.of();
        return new BatchSaved(
                after.revision().value(),
                judged.items().stream().map(item -> result(item, versions)).toList(),
                versions);
    }

    private ItemResult result(final FieldsOfMany.Item item, final Map<String, String> versions) {
        final @Nullable RuntimeException refusal = item.refusal();
        return new ItemResult(
                item.item(),
                null,
                ItemResult.OutcomeEnum.valueOf(item.outcome().name()),
                null,
                refusal == null ? versions.get(item.item()) : null,
                item.raised(),
                refusal == null ? null : items.refused(refusal));
    }
}
