package org.fuin.porelo.planner.store.tracker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.command.Expectation;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.LocalId;
import org.fuin.porelo.issues.api.model.Part;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandWritten;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs a plan's batches through one call of {@link IssueTracker#execute(List, Duration)} and
 * answers each planner command's outcome, with no read of its own: what the tracker's answer
 * carries is all it knows. The batches of a plan are independent of each other, so they go in one
 * call and the tracker may send them side by side. What a command writes only once the rest of it
 * stands goes in a second call, and only for a command whose first part is done.
 *
 * <p>How the tracker's answer becomes a planner command's outcome:
 *
 * <table>
 *   <caption>Outcome of a planner command</caption>
 *   <tr><th>The tracker answers</th><th>The command is</th></tr>
 *   <tr><td>the command in the plan's unchanged commands</td><td>Unchanged</td></tr>
 *   <tr><td>{@code Written}, each of its commands Done or Unchanged</td>
 *       <td>Done, with what a create made; Unchanged when none was Done</td></tr>
 *   <tr><td>{@code Written}, one of its commands Partly, or one Failed after one Done</td>
 *       <td>Partly, with the failure</td></tr>
 *   <tr><td>{@code Written}, one of its commands Failed and none Done</td>
 *       <td>Failed, with the failure</td></tr>
 *   <tr><td>{@code Written}, one of its commands Unknown</td><td>Unknown</td></tr>
 *   <tr><td>{@code Written}, one of its commands NotSent after one Done</td>
 *       <td>Partly, with what stopped the batch</td></tr>
 *   <tr><td>{@code Written}, one of its commands NotSent and none Done</td>
 *       <td>NotSent, a rate limit or a refused access that stopped the batch kept in
 *       {@link Ran#failures()}</td></tr>
 *   <tr><td>{@code Written} without a result for one of its commands</td><td>Unknown</td></tr>
 *   <tr><td>{@code Conflict}</td><td>Conflict, the changed parts as places</td></tr>
 *   <tr><td>{@code NotWritten} naming one of its commands</td><td>Failed, with the failure</td></tr>
 *   <tr><td>{@code NotWritten} as not reachable in time</td>
 *       <td>NotSent, the failure kept in {@link Ran#failures()}, whichever command it names</td></tr>
 *   <tr><td>{@code NotWritten} naming another or none</td>
 *       <td>NotSent, the failure kept in {@link Ran#failures()} when it names none or meets every
 *       command alike</td></tr>
 *   <tr><td>the call throws a {@link TrackerException} whose failure comes before anything is
 *       sent: {@code RateLimited}, {@code CredentialRefused}, {@code NotFound},
 *       {@code NotSupported} or {@code Invalid}</td>
 *       <td>NotSent, the failure kept in {@link Ran#failures()}, a rate limit's wait in
 *       {@link Ran#retryAfter()}</td></tr>
 *   <tr><td>the call throws a {@link TrackerException} whose failure may come after the request
 *       left: {@code Unreachable}, {@code Internal} or {@code Refused}</td>
 *       <td>Unknown, with the exception, so a create is never sent again unseen</td></tr>
 *   <tr><td>the call throws anything else, or answers out of its contract</td><td>Unknown</td></tr>
 *   <tr><td>several batches</td>
 *       <td>Unknown when one is Unknown; Partly when one wrote (Done or Partly) and another did
 *       not (Failed, Conflict or NotSent), so the written half is never sent again; otherwise the
 *       worst: Failed, Conflict, NotSent, Done, Unchanged</td></tr>
 * </table>
 */
final class PlanRun {

    private static final Logger LOG = LoggerFactory.getLogger(PlanRun.class);

    /** The worst outcome first, so a command spread over batches takes the lowest rank. */
    private static final List<Class<? extends CommandWritten>> WORST_FIRST =
            List.of(
                    CommandWritten.Unknown.class,
                    CommandWritten.Partly.class,
                    CommandWritten.Failed.class,
                    CommandWritten.Conflict.class,
                    CommandWritten.NotSent.class,
                    CommandWritten.Done.class,
                    CommandWritten.Unchanged.class);

    /**
     * What a run came to.
     *
     * @param commands one outcome per planner command of the plan, in the order of the plan's
     *     batches, then its unchanged commands
     * @param issues the issues the tracker answered, as they stand after the write, for the store
     *     to lay on its board; each once
     * @param failures why each command answered NotSent was not sent, by its planner id, where the
     *     tracker named a failure
     * @param made each issue the batches made, by the reference the tracker named it with, with
     *     what the batch wrote of its place on the project
     * @param moved the issues whose move into a column the tracker told written, not unchanged
     * @param limit the rate limit with the longest wait the tracker told, beside a written part
     *     too, or null when it told none
     * @param stories what became of the writes of stories' Status
     */
    record Ran(
            List<CommandWritten> commands,
            List<Issue> issues,
            Map<String, Failure> failures,
            Map<IssueRef, Made> made,
            Set<IssueRef> moved,
            Failure.@Nullable RateLimited limit,
            Stories stories) {

        /** Copies the collections. */
        Ran {
            commands = List.copyOf(commands);
            issues = List.copyOf(issues);
            failures = Map.copyOf(failures);
            made = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(made));
            moved = Set.copyOf(moved);
        }

        /**
         * Answers how long the tracker asked to wait before the next call.
         *
         * @return the longest wait a rate limit named, or empty when none did
         */
        Optional<Duration> retryAfter() {
            return failures.values().stream()
                    .filter(Failure.RateLimited.class::isInstance)
                    .map(failure -> ((Failure.RateLimited) failure).retryAfter())
                    .max(Duration::compareTo);
        }
    }

    /**
     * What became of the stories' Status a plan writes after their issues.
     *
     * @param written the stories that hold it now
     * @param left why one was not written though all its save's commands beside it stand, by the
     *     tracker's reference of the story, or the local id of one its answer did not name
     */
    record Stories(Set<IssueRef> written, Map<IssueId, String> left) {

        /** Copies the collections. */
        Stories {
            written = Set.copyOf(written);
            left = Map.copyOf(left);
        }
    }

    /**
     * An issue a batch made, with what the batch wrote of its place on the project: the tracker may
     * answer it, or show it read by name, before its project holds it, so the store lays it with
     * what the save itself wrote.
     *
     * @param scope the scope the batch made it in, which names its repository
     * @param placed whether the batch put it on the project and the tracker answered that done
     * @param column the column the batch moved it to, or null when it moved it to none
     * @param fields the project's fields the batch set on it
     * @param parent the issue the batch hung it under, or null for none
     * @param children the issues the batch hung under it
     */
    record Made(
            org.fuin.porelo.issues.api.model.ScopeRef scope,
            boolean placed,
            @Nullable String column,
            Map<
                            org.fuin.porelo.issues.api.model.FieldName,
                            org.fuin.porelo.issues.api.model.FieldValue>
                    fields,
            @Nullable IssueRef parent,
            List<IssueRef> children) {

        /** Copies the fields and the children. */
        Made {
            fields = Map.copyOf(fields);
            children = List.copyOf(children);
        }
    }

    /** Why a command's later step is not sent when its issue moved since the step before it. */
    private static final Failure CHANGED =
            new Failure.Unreachable("the issue changed between two steps of one save");

    private final IssueTracker tracker;

    private final Duration within;

    /** The tracker's field that holds the priority, which a conflict names as such. */
    private final String priority;

    /**
     * Makes the run for one tracker.
     *
     * @param tracker the tracker the batches go to
     * @param within how long the tracker may take for them, its lookup of a lost answer included
     */
    PlanRun(final IssueTracker tracker, final Duration within) {
        this(tracker, within, FieldNames.PRIORITY);
    }

    /**
     * Makes the run for one tracker that names the field of the priority itself.
     *
     * @param tracker the tracker the batches go to
     * @param within how long the tracker may take for them, its lookup of a lost answer included
     * @param priority the name of the tracker's field that holds the priority
     */
    PlanRun(final IssueTracker tracker, final Duration within, final String priority) {
        this.tracker = tracker;
        this.within = within;
        this.priority = priority;
    }

    /**
     * Writes a plan.
     *
     * @param plan the plan
     * @return each planner command's outcome and the issues the tracker answered
     */
    Ran run(final Batches.Plan plan) {
        final Ran first = sent(plan);
        if (plan.after().isEmpty()) {
            return first;
        }
        final Map<String, CommandWritten> outcomes = new LinkedHashMap<>();
        first.commands().forEach(each -> outcomes.put(each.command(), each));
        final Map<IssueRef, Issue> issues = new LinkedHashMap<>();
        first.issues().forEach(issue -> issues.put(issue.ref(), issue));
        final Map<String, Failure> failures = new LinkedHashMap<>(first.failures());
        Failure.@Nullable RateLimited limit = first.limit();
        final int steps =
                plan.after().stream().mapToInt(each -> each.steps().size()).max().orElse(0);
        for (int step = 0; step < steps; step++) {
            final List<Batches.Planned> next = new ArrayList<>();
            for (final Batches.After each : plan.after()) {
                if (step >= each.steps().size() || !stands(outcomes.get(each.command()))) {
                    continue;
                }
                final Issue now = issues.get(each.issue());
                if (limit != null) {
                    // The wait the tracker asked for holds for what is left as well.
                    left(outcomes, failures, each.command(), limit);
                } else if (now == null) {
                    // Without the version it stands in, it is never written over.
                    left(outcomes, failures, each.command(), CHANGED);
                } else {
                    next.add(
                            new Batches.Planned(
                                    new Batch(
                                            new BatchId(each.command() + "/after-" + step),
                                            List.of(
                                                    Expectation.unchanged(
                                                            each.issue(), now.version())),
                                            each.steps().get(step)),
                                    List.of(each.command())));
                }
            }
            if (next.isEmpty()) {
                break;
            }
            final Ran ran = sent(new Batches.Plan(next, List.of()));
            for (final CommandWritten each : ran.commands()) {
                final Failure why = ran.failures().get(each.command());
                if (why != null) {
                    left(outcomes, failures, each.command(), why);
                } else if (each instanceof CommandWritten.Conflict) {
                    left(outcomes, failures, each.command(), CHANGED);
                } else {
                    outcomes.merge(each.command(), each, PlanRun::worse);
                }
            }
            ran.issues().forEach(issue -> issues.put(issue.ref(), issue));
            if (ran.limit() != null) {
                limit = longer(limit, ran.limit());
            }
        }
        return new Ran(
                List.copyOf(outcomes.values()),
                List.copyOf(issues.values()),
                failures,
                first.made(),
                first.moved(),
                limit,
                first.stories());
    }

    private static boolean stands(final @Nullable CommandWritten written) {
        return written instanceof CommandWritten.Done
                || written instanceof CommandWritten.Unchanged;
    }

    /**
     * Tells a command whose later step was not sent: told not reached, it is planned and sent
     * again, which finishes it from what stands. A limit is told as written in part, so the issue
     * as it stands now is laid on the board and the wait is kept.
     */
    private static void left(
            final Map<String, CommandWritten> outcomes,
            final Map<String, Failure> failures,
            final String command,
            final Failure why) {
        if (why instanceof Failure.Unreachable) {
            outcomes.put(command, new CommandWritten.NotSent(command));
            failures.put(command, why);
        } else {
            outcomes.put(command, new CommandWritten.Partly(command, new TrackerException(why)));
        }
    }

    /** Sends a plan's batches in one call. */
    private Ran sent(final Batches.Plan plan) {
        final Map<String, CommandWritten> outcomes = new LinkedHashMap<>();
        final Map<IssueRef, Issue> issues = new LinkedHashMap<>();
        final Map<String, Failure> failures = new LinkedHashMap<>();
        final Map<IssueRef, Made> made = new LinkedHashMap<>();
        final Set<IssueRef> moved = new LinkedHashSet<>();
        Failure.@Nullable RateLimited limit = null;
        final Map<LocalId, IssueRef> as = new LinkedHashMap<>();
        final Set<IssueRef> followed = new LinkedHashSet<>();
        final Map<IssueId, String> left = new LinkedHashMap<>();
        if (!plan.batches().isEmpty()) {
            final List<Batch> batches =
                    plan.batches().stream().map(Batches.Planned::batch).toList();
            final Map<BatchId, Failure> refusedStories = new LinkedHashMap<>();
            final Map<BatchId, RuntimeException> thrownAgain = new LinkedHashMap<>();
            List<BatchResult> answered;
            RuntimeException caught = null;
            try {
                answered = tracker.execute(batches, within);
                if (answers(batches, answered)) {
                    answered =
                            withoutStories(plan.batches(), answered, refusedStories, thrownAgain);
                }
            } catch (final RuntimeException e) {
                // A tracker answers its failures in the results; a throw is the call itself.
                answered = List.of();
                caught = e;
            }
            if (caught == null && !answers(batches, answered)) {
                caught =
                        new IllegalStateException(
                                "The tracker answered other batches than were sent.");
            }
            if (caught instanceof TrackerException refused) {
                limit = longer(limit, refused.failure());
            }
            for (final RuntimeException again : thrownAgain.values()) {
                if (again instanceof TrackerException refused) {
                    limit = longer(limit, refused.failure());
                }
            }
            if (limit(answered) instanceof Failure.RateLimited told) {
                limit = longer(limit, told);
            }
            final List<BatchResult> results = answered;
            final RuntimeException thrownFirst = caught;
            for (int i = 0; i < plan.batches().size(); i++) {
                final Batches.Planned planned = plan.batches().get(i);
                final RuntimeException thrown =
                        thrownFirst != null ? thrownFirst : thrownAgain.get(planned.batch().id());
                final Map<String, CommandWritten> each;
                if (thrown instanceof TrackerException refused && unsent(refused.failure())) {
                    each = notSent(planned, refused.failure(), failures);
                } else if (thrown != null) {
                    each = all(planned, id -> new CommandWritten.Unknown(id, thrown));
                } else {
                    each = outcome(planned, results.get(i), issues, failures);
                    if (results.get(i) instanceof BatchResult.Written written) {
                        made.putAll(made(planned, written));
                        moved.addAll(moved(planned, written));
                        as.putAll(written.created());
                        stories(planned, written, refusedStories, followed, left);
                    }
                }
                each.forEach((id, written) -> outcomes.merge(id, written, PlanRun::worse));
            }
        }
        for (final String id : plan.unchanged()) {
            outcomes.merge(id, new CommandWritten.Unchanged(id), PlanRun::worse);
        }
        for (final String id : plan.stale()) {
            outcomes.merge(
                    id,
                    new CommandWritten.Conflict(id, List.of(Place.Kind.ITEM.name())),
                    PlanRun::worse);
        }
        plan.taken()
                .forEach(
                        (id, parts) ->
                                outcomes.merge(
                                        id,
                                        new CommandWritten.Conflict(
                                                id,
                                                parts.stream()
                                                        .map(
                                                                part ->
                                                                        org.fuin.porelo.planner
                                                                                        .store
                                                                                        .CommandQueue
                                                                                        .Known
                                                                                        .Untold
                                                                                        .THEIRS
                                                                                + part)
                                                        .toList()),
                                        PlanRun::worse));
        plan.named()
                .forEach((id, all) -> outcomes.computeIfPresent(id, (i, w) -> named(w, all, as)));
        outcomes.keySet().stream()
                .filter(id -> !(outcomes.get(id) instanceof CommandWritten.NotSent))
                .toList()
                .forEach(failures::remove);
        return new Ran(
                List.copyOf(outcomes.values()),
                List.copyOf(issues.values()),
                failures,
                made,
                moved,
                limit,
                new Stories(followed, left));
    }

    /**
     * Sends each batch the tracker's check refused for a story's Status again without it: the check
     * refuses a batch whole, and a story's Status never keeps its issue from being saved.
     *
     * @param refused takes why each such batch was refused
     * @param thrown takes, for each batch sent again, the failure of that second call, which says
     *     nothing of what the first one wrote
     * @return the answers, with those of the batches sent again in their places
     */
    private List<BatchResult> withoutStories(
            final List<Batches.Planned> planned,
            final List<BatchResult> answered,
            final Map<BatchId, Failure> refused,
            final Map<BatchId, RuntimeException> thrown) {
        final Map<BatchId, Batch> again = new LinkedHashMap<>();
        for (int i = 0; i < planned.size(); i++) {
            final Batch batch = planned.get(i).batch();
            final Set<CommandId> stories = planned.get(i).stories();
            if (answered.get(i) instanceof BatchResult.NotWritten not
                    && not.command() != null
                    && stories.contains(not.command())) {
                refused.put(batch.id(), not.why());
                again.put(
                        batch.id(),
                        new Batch(
                                batch.id(),
                                batch.expectations(),
                                batch.commands().stream()
                                        .filter(each -> !stories.contains(each.id()))
                                        .toList()));
            }
        }
        if (again.isEmpty()) {
            return answered;
        }
        final List<Batch> batches = List.copyOf(again.values());
        final List<BatchResult> rest;
        try {
            rest = tracker.execute(batches, within);
            if (!answers(batches, rest)) {
                throw new IllegalStateException(
                        "The tracker answered other batches than were sent.");
            }
        } catch (final RuntimeException e) {
            again.keySet().forEach(id -> thrown.put(id, e));
            return answered;
        }
        final Map<BatchId, BatchResult> by = new LinkedHashMap<>();
        rest.forEach(each -> by.put(each.batch(), each));
        return answered.stream().map(each -> by.getOrDefault(each.batch(), each)).toList();
    }

    /**
     * Tells the stories a written batch gave their Status, and those it did not though every other
     * command of it stands; where one of those does not stand, that is what is told.
     */
    private static void stories(
            final Batches.Planned planned,
            final BatchResult.Written written,
            final Map<BatchId, Failure> refused,
            final Set<IssueRef> followed,
            final Map<IssueId, String> left) {
        final Map<CommandId, CommandResult> results = new LinkedHashMap<>();
        written.commands().forEach(result -> results.put(result.command(), result));
        final boolean whole =
                planned.batch().commands().stream()
                        .filter(each -> !planned.stories().contains(each.id()))
                        .allMatch(each -> stands(results.get(each.id())));
        for (final org.fuin.porelo.issues.api.command.Command each : planned.batch().commands()) {
            if (!planned.stories().contains(each.id())
                    || !(each instanceof org.fuin.porelo.issues.api.command.Command.MoveTo move)) {
                continue;
            }
            final IssueRef ref = named(move.issue(), written);
            if (stands(results.get(each.id()))) {
                if (ref != null) {
                    followed.add(ref);
                }
            } else if (whole) {
                left.put(
                        ref == null ? move.issue() : ref,
                        why(results.get(each.id()), refused.get(planned.batch().id())));
            }
        }
    }

    private static boolean stands(final @Nullable CommandResult result) {
        return result instanceof CommandResult.Done || result instanceof CommandResult.Unchanged;
    }

    /** Why a story's Status was not written, for the log. */
    private static String why(
            final @Nullable CommandResult result, final @Nullable Failure refused) {
        final Failure why =
                switch (result) {
                    case CommandResult.Failed failed -> failed.why();
                    case CommandResult.Partly partly -> partly.why();
                    case CommandResult.Unknown unknown -> unknown.why();
                    case null, default -> refused;
                };
        return why == null ? "the tracker did not say why" : why.toString();
    }

    /** The rate limit with the longest wait the answers name, or null when they name none. */
    static Failure.@Nullable RateLimited limit(final List<BatchResult> answered) {
        Failure.@Nullable RateLimited limit = null;
        for (final BatchResult result : answered) {
            for (final Failure told : failures(result)) {
                limit = longer(limit, told);
            }
        }
        return limit;
    }

    /** Every failure a batch's answer names. */
    private static List<Failure> failures(final BatchResult result) {
        return switch (result) {
            case BatchResult.NotWritten not -> List.of(not.why());
            case BatchResult.Conflict ignored -> List.of();
            case BatchResult.Written written -> {
                final List<Failure> told = new ArrayList<>();
                for (final CommandResult each : written.commands()) {
                    switch (each) {
                        case CommandResult.Failed failed -> told.add(failed.why());
                        case CommandResult.Partly partly -> told.add(partly.why());
                        case CommandResult.Unknown unknown -> told.add(unknown.why());
                        default -> {}
                    }
                }
                yield told;
            }
        };
    }

    /** The rate limit with the longer wait, of the one held and a failure that may be one. */
    private static Failure.@Nullable RateLimited longer(
            final Failure.@Nullable RateLimited held, final Failure told) {
        return told instanceof Failure.RateLimited limited
                        && (held == null || limited.retryAfter().compareTo(held.retryAfter()) > 0)
                ? limited
                : held;
    }

    /** The issues a written batch moved into a column, by the tracker's own word. */
    private static Set<IssueRef> moved(
            final Batches.Planned planned, final BatchResult.Written written) {
        final Set<CommandId> done = new java.util.HashSet<>();
        for (final CommandResult result : written.commands()) {
            if (result instanceof CommandResult.Done) {
                done.add(result.command());
            }
        }
        final Set<IssueRef> moved = new LinkedHashSet<>();
        for (final org.fuin.porelo.issues.api.command.Command each : planned.batch().commands()) {
            if (each instanceof org.fuin.porelo.issues.api.command.Command.MoveTo move
                    && done.contains(move.id())
                    && move.issue() instanceof IssueRef ref) {
                moved.add(ref);
            }
        }
        return moved;
    }

    /**
     * The issues a written batch made, each with what the batch wrote of its place on the project;
     * one the answer's created map does not name is left out, since nothing tells its reference.
     */
    private static Map<IssueRef, Made> made(
            final Batches.Planned planned, final BatchResult.Written written) {
        final Map<CommandId, CommandResult> results = new LinkedHashMap<>();
        written.commands().forEach(result -> results.put(result.command(), result));
        final Links links = Links.of(planned, results, written);
        final Map<IssueRef, Made> made = new LinkedHashMap<>();
        final List<org.fuin.porelo.issues.api.command.Command> commands =
                planned.batch().commands();
        for (final org.fuin.porelo.issues.api.command.Command command : commands) {
            if (!(command
                    instanceof org.fuin.porelo.issues.api.command.Command.CreateIssue create)) {
                continue;
            }
            final IssueRef ref = written.created().get(create.as());
            if (ref == null) {
                continue;
            }
            boolean placed = false;
            String column = null;
            final Map<
                            org.fuin.porelo.issues.api.model.FieldName,
                            org.fuin.porelo.issues.api.model.FieldValue>
                    fields = new LinkedHashMap<>();
            for (final org.fuin.porelo.issues.api.command.Command each : commands) {
                final boolean done =
                        results.get(each.id()) instanceof CommandResult.Done
                                || results.get(each.id()) instanceof CommandResult.Unchanged;
                switch (each) {
                    case org.fuin.porelo.issues.api.command.Command.PutOnBoard put
                            when done && create.as().equals(put.issue()) ->
                            placed = true;
                    case org.fuin.porelo.issues.api.command.Command.MoveTo move
                            when done && create.as().equals(move.issue()) ->
                            column = move.column();
                    case org.fuin.porelo.issues.api.command.Command.SetField set
                            when done && create.as().equals(set.issue()) ->
                            fields.put(set.field(), set.value());
                    default -> {}
                }
            }
            made.put(
                    ref,
                    new Made(
                            create.scope(),
                            placed,
                            column,
                            fields,
                            links.parents().get(ref),
                            links.children().getOrDefault(ref, List.of())));
        }
        return made;
    }

    /**
     * The links the commands of a batch that stand leave among the issues it names, each as the
     * last of them set it.
     *
     * @param parents the parent of each issue hung under one
     * @param children the issues hung under each parent, in their order
     */
    private record Links(Map<IssueRef, IssueRef> parents, Map<IssueRef, List<IssueRef>> children) {

        static Links of(
                final Batches.Planned planned,
                final Map<CommandId, CommandResult> results,
                final BatchResult.Written written) {
            final Links links = new Links(new LinkedHashMap<>(), new LinkedHashMap<>());
            for (final org.fuin.porelo.issues.api.command.Command each :
                    planned.batch().commands()) {
                final boolean done =
                        results.get(each.id()) instanceof CommandResult.Done
                                || results.get(each.id()) instanceof CommandResult.Unchanged;
                if (!done
                        || !(each
                                instanceof
                                org.fuin.porelo.issues.api.command.Command.SetChildren set)) {
                    continue;
                }
                final IssueRef parent = named(set.issue(), written);
                if (parent == null) {
                    continue;
                }
                switch (set.children()) {
                    case Members.Exactly<IssueId> exactly -> {
                        links.takeOut(
                                parent,
                                List.copyOf(links.children().getOrDefault(parent, List.of())));
                        links.hang(parent, named(exactly.all(), written));
                    }
                    case Members.Changed<IssueId> changed -> {
                        links.takeOut(parent, named(changed.removed(), written));
                        links.hang(parent, named(changed.added(), written));
                    }
                }
            }
            return links;
        }

        private void takeOut(final IssueRef parent, final List<IssueRef> gone) {
            gone.forEach(child -> parents.remove(child, parent));
            children.computeIfAbsent(parent, none -> new ArrayList<>()).removeAll(gone);
        }

        /** Hangs issues under a parent, each out of the one this batch hung it under before. */
        private void hang(final IssueRef parent, final List<IssueRef> added) {
            for (final IssueRef child : added) {
                final IssueRef before = parents.put(child, parent);
                if (before != null && !before.equals(parent)) {
                    Objects.requireNonNull(children.get(before)).remove(child);
                }
                final List<IssueRef> under =
                        children.computeIfAbsent(parent, none -> new ArrayList<>());
                if (!under.contains(child)) {
                    under.add(child);
                }
            }
        }
    }

    private static List<IssueRef> named(
            final List<IssueId> ids, final BatchResult.Written written) {
        final List<IssueRef> refs = new ArrayList<>();
        for (final IssueId id : ids) {
            final IssueRef ref = named(id, written);
            if (ref != null) {
                refs.add(ref);
            }
        }
        return refs;
    }

    /** The tracker's reference of an issue a batch names, or null for one its answer left out. */
    private static @Nullable IssueRef named(final IssueId id, final BatchResult.Written written) {
        return id instanceof IssueRef ref ? ref : written.created().get(id);
    }

    /** Whether a failure of the whole call is certain to come before anything was sent. */
    static boolean unsent(final Failure failure) {
        return switch (failure) {
            case Failure.RateLimited ignored -> true;
            case Failure.CredentialRefused ignored -> true;
            case Failure.NotFound ignored -> true;
            case Failure.NotSupported ignored -> true;
            case Failure.Invalid ignored -> true;
            case Failure.Refused ignored -> false;
            case Failure.Unreachable ignored -> false;
            case Failure.NotLoaded ignored -> false;
            case Failure.Internal ignored -> false;
        };
    }

    private static boolean answers(final List<Batch> batches, final List<BatchResult> results) {
        if (batches.size() != results.size()) {
            return false;
        }
        for (int i = 0; i < batches.size(); i++) {
            if (!batches.get(i).id().equals(results.get(i).batch())) {
                return false;
            }
        }
        return true;
    }

    private Map<String, CommandWritten> outcome(
            final Batches.Planned planned,
            final BatchResult result,
            final Map<IssueRef, Issue> issues,
            final Map<String, Failure> failures) {
        return switch (result) {
            case BatchResult.Written written -> {
                written.issues().forEach(issue -> issues.put(issue.ref(), issue));
                final Map<String, CommandWritten> each = written(planned, written);
                final Failure stop = stop(written);
                if (stop != null && ofEveryCall(stop)) {
                    // What turned one command away turns away those not sent after it as well.
                    each.values().stream()
                            .filter(CommandWritten.NotSent.class::isInstance)
                            .forEach(one -> failures.putIfAbsent(one.command(), stop));
                }
                yield each;
            }
            case BatchResult.Conflict conflict -> {
                conflict.issues().forEach(issue -> issues.put(issue.ref(), issue));
                LOG.info(
                        "The tracker refused batch {} as changed: {}",
                        conflict.batch().value(),
                        changed(conflict.changed()));
                final List<String> places = places(conflict.changed());
                // Named by the tracker's references; the store names them by the board's ids.
                final List<String> moved =
                        conflict.changed().keySet().stream().map(IssueRef::value).sorted().toList();
                yield all(planned, id -> new CommandWritten.Conflict(id, places, moved));
            }
            case BatchResult.NotWritten unsent when unsent.why() instanceof Failure.Unreachable ->
                    // The time given ended before anything of the batch was sent, as behind
                    // another call of the same board: no command is at fault, and all may go again.
                    notSent(planned, unsent.why(), failures);
            case BatchResult.NotWritten refused -> {
                final CommandId atFault = refused.command();
                final String owner = atFault == null ? null : owner(planned, atFault);
                // A refusal of one command is no reason of those beside it, which were not sent.
                final Map<String, CommandWritten> each =
                        owner == null || ofEveryCall(refused.why())
                                ? notSent(planned, refused.why(), failures)
                                : all(planned, CommandWritten.NotSent::new);
                if (owner != null) {
                    each.put(
                            owner,
                            new CommandWritten.Failed(owner, new TrackerException(refused.why())));
                }
                yield each;
            }
        };
    }

    /** The failure a written batch stopped at, or null when none of its commands failed. */
    private static @Nullable Failure stop(final BatchResult.Written written) {
        for (final CommandResult result : written.commands()) {
            switch (result) {
                case CommandResult.Failed failed -> {
                    return failed.why();
                }
                case CommandResult.Partly partly -> {
                    return partly.why();
                }
                default -> {}
            }
        }
        return null;
    }

    /** Whether a failure meets every call alike, whatever command met it first. */
    private static boolean ofEveryCall(final Failure failure) {
        return failure instanceof Failure.RateLimited
                || failure instanceof Failure.CredentialRefused;
    }

    private static Map<String, CommandWritten> notSent(
            final Batches.Planned planned, final Failure why, final Map<String, Failure> failures) {
        planned.commands().forEach(id -> failures.putIfAbsent(id, why));
        return all(planned, CommandWritten.NotSent::new);
    }

    private static Map<String, CommandWritten> all(
            final Batches.Planned planned,
            final java.util.function.Function<String, CommandWritten> made) {
        final Map<String, CommandWritten> each = new LinkedHashMap<>();
        planned.commands().forEach(id -> each.put(id, made.apply(id)));
        return each;
    }

    /** Folds the results of the batch's tracker commands into one outcome per planner command. */
    private static Map<String, CommandWritten> written(
            final Batches.Planned planned, final BatchResult.Written written) {
        final Map<String, List<CommandResult>> byOwner = new LinkedHashMap<>();
        planned.commands().forEach(id -> byOwner.put(id, new ArrayList<>()));
        for (final CommandResult result : written.commands()) {
            if (planned.stories().contains(result.command())) {
                continue;
            }
            final String owner = owner(planned, result.command());
            if (owner == null) {
                throw new IllegalStateException(
                        "The plan names no command for " + result.command() + ".");
            }
            byOwner.computeIfAbsent(owner, id -> new ArrayList<>()).add(result);
        }
        final Set<CommandId> answered = new java.util.HashSet<>();
        written.commands().forEach(result -> answered.add(result.command()));
        final Set<String> unanswered = new LinkedHashSet<>();
        for (final org.fuin.porelo.issues.api.command.Command command :
                planned.batch().commands()) {
            final String owner = owner(planned, command.id());
            if (owner != null
                    && !answered.contains(command.id())
                    && !planned.stories().contains(command.id())) {
                unanswered.add(owner);
            }
        }
        final Map<String, CommandWritten> each = new LinkedHashMap<>();
        byOwner.forEach(
                (id, results) ->
                        each.put(
                                id,
                                unanswered.contains(id)
                                        ? new CommandWritten.Unknown(
                                                id,
                                                new IllegalStateException(
                                                        "The tracker answered no result for a"
                                                                + " command it wrote."))
                                        : fold(id, results, planned, written)));
        return each;
    }

    private static CommandWritten fold(
            final String id,
            final List<CommandResult> results,
            final Batches.Planned planned,
            final BatchResult.Written written) {
        boolean done = false;
        boolean sent = false;
        boolean left = false;
        Failure failed = null;
        Failure partly = null;
        Failure unknown = null;
        boolean lookedUp = true;
        final Set<String> matches = new LinkedHashSet<>();
        for (final CommandResult result : results) {
            switch (result) {
                case CommandResult.Done ignored -> {
                    done = true;
                    sent = true;
                }
                case CommandResult.Unchanged ignored -> sent = true;
                case CommandResult.Partly part -> partly = part.why();
                case CommandResult.Failed fail -> failed = fail.why();
                case CommandResult.Unknown one -> {
                    unknown = unknown == null ? one.why() : unknown;
                    // One step nobody looked up leaves the whole command to be looked up.
                    lookedUp &= one.lookedUp();
                    matches.addAll(one.matches());
                }
                case CommandResult.NotSent ignored -> left = true;
            }
        }
        if (unknown != null) {
            return new CommandWritten.Unknown(
                    id, new TrackerException(unknown), lookedUp, List.copyOf(matches), null);
        }
        if (partly != null) {
            return new CommandWritten.Partly(
                    id, new TrackerException(partly), created(id, planned, written));
        }
        if (failed != null) {
            return done
                    ? new CommandWritten.Partly(
                            id, new TrackerException(failed), created(id, planned, written))
                    : new CommandWritten.Failed(id, new TrackerException(failed));
        }
        if (left) {
            // A step of it never left, so it is not whole, whatever stands before that step.
            final Failure stop = stop(written);
            return done
                    ? new CommandWritten.Partly(
                            id,
                            stop != null
                                    ? new TrackerException(stop)
                                    : new IllegalStateException(
                                            "The tracker left a step of the command unsent."),
                            created(id, planned, written))
                    : new CommandWritten.NotSent(id);
        }
        if (done) {
            return new CommandWritten.Done(id, created(id, planned, written));
        }
        return sent ? new CommandWritten.Unchanged(id) : new CommandWritten.NotSent(id);
    }

    /**
     * The outcome of a create that took an item an earlier try left, naming that item: it stands as
     * the create's own, also where nothing was left to write on it. An issue of it the tracker
     * named nothing for is left out.
     */
    private static CommandWritten named(
            final CommandWritten written,
            final List<IssueId> all,
            final Map<LocalId, IssueRef> as) {
        final List<String> refs =
                all.stream()
                        .map(
                                id ->
                                        switch (id) {
                                            case IssueRef ref -> ref;
                                            case LocalId local -> as.get(local);
                                        })
                        .filter(java.util.Objects::nonNull)
                        .map(IssueRef::value)
                        .toList();
        final CommandOutcome.Created created =
                new CommandOutcome.Created(refs.getFirst(), refs.subList(1, refs.size()));
        return switch (written) {
            case CommandWritten.Done done -> new CommandWritten.Done(done.command(), created);
            case CommandWritten.Unchanged same -> new CommandWritten.Done(same.command(), created);
            case CommandWritten.Partly partly ->
                    new CommandWritten.Partly(partly.command(), partly.why(), created);
            default -> written;
        };
    }

    /** What a planner command's creates made, the story first when it made one. */
    private static CommandOutcome.@Nullable Created created(
            final String id, final Batches.Planned planned, final BatchResult.Written written) {
        final List<LocalId> made = new ArrayList<>();
        for (final org.fuin.porelo.issues.api.command.Command command :
                planned.batch().commands()) {
            if (command instanceof org.fuin.porelo.issues.api.command.Command.CreateIssue create
                    && id.equals(owner(planned, create.id()))) {
                made.add(create.as());
            }
        }
        if (made.isEmpty()) {
            return null;
        }
        final LocalId story = Batches.storyLocal(id);
        final LocalId first = made.contains(story) ? story : made.getFirst();
        final IssueRef item = written.created().get(first);
        if (item == null) {
            return null;
        }
        final List<String> issues = new ArrayList<>();
        for (final LocalId local : made) {
            final IssueRef ref = written.created().get(local);
            if (!local.equals(first) && ref != null) {
                issues.add(ref.value());
            }
        }
        return new CommandOutcome.Created(item.value(), issues);
    }

    /**
     * The planner command a tracker command belongs to: a batch of one planner command owns all of
     * its commands; otherwise the command's id begins with its planner command's id.
     */
    private static @Nullable String owner(final Batches.Planned planned, final CommandId command) {
        if (planned.commands().size() == 1) {
            return planned.commands().getFirst();
        }
        String found = null;
        for (final String id : planned.commands()) {
            if (command.value().startsWith(id + "/")
                    && (found == null || id.length() > found.length())) {
                found = id;
            }
        }
        return found;
    }

    /** Each issue the tracker named changed with the parts it named, for the log. */
    static String changed(final Map<IssueRef, Set<Part>> changed) {
        if (changed.isEmpty()) {
            return "no issue named";
        }
        final List<String> each = new ArrayList<>();
        changed.forEach(
                (ref, parts) ->
                        each.add(
                                ref.value()
                                        + " "
                                        + (parts.isEmpty()
                                                ? "(no part named)"
                                                : parts.stream()
                                                        .map(PlanRun::part)
                                                        .toList()
                                                        .toString())));
        return String.join(", ", each);
    }

    private static String part(final Part part) {
        return switch (part) {
            case Part.Own own -> own.name();
            case Part.BoardField field -> "field " + field.name().value();
        };
    }

    /** The changed parts as the store's places, each once; an issue is named by none of them. */
    private List<String> places(final Map<IssueRef, Set<Part>> changed) {
        final Set<String> places = new LinkedHashSet<>();
        changed.values().forEach(parts -> parts.forEach(part -> places.add(place(part))));
        final List<String> named = new ArrayList<>(places);
        if (named.isEmpty()) {
            named.add(Place.Kind.ITEM.name());
        }
        return named.size() > Written.Conflict.MOST
                ? named.subList(0, Written.Conflict.MOST)
                : named;
    }

    private String place(final Part part) {
        return switch (part) {
            case Part.Own own ->
                    switch (own) {
                        case TITLE -> Place.Kind.TITLE.name();
                        case BODY -> Place.Kind.BODY.name();
                        case OPEN, COLUMN -> Place.Kind.STATE.name();
                        case LABELS -> Place.Kind.LABEL.name();
                        case PARENT -> Place.Kind.PARENT.name();
                        case CHILDREN -> Place.Kind.SUB_ISSUES.name();
                        case BLOCKED_BY -> Place.Kind.BLOCKERS.name();
                        case RANK -> Place.Kind.FIELD.name() + ":" + FieldNames.RANK;
                        case TYPE, ASSIGNEES, ON_BOARD -> Place.Kind.ITEM.name();
                    };
            case Part.BoardField field -> {
                final String name = field.name().value();
                if (FieldNames.WORKER.equals(name)) {
                    yield Place.Kind.WORKER.name();
                }
                if (priority.equals(name)) {
                    yield Place.Kind.PRIORITY.name();
                }
                final String named = Place.Kind.FIELD.name() + ":" + name;
                yield Written.Conflict.PLACE.matcher(named).matches()
                        ? named
                        : Place.Kind.FIELD.name();
            }
        };
    }

    private static CommandWritten worse(final CommandWritten one, final CommandWritten other) {
        if (one instanceof CommandWritten.Unknown || other instanceof CommandWritten.Unknown) {
            return one instanceof CommandWritten.Unknown ? one : other;
        }
        if (wrote(one) && notWritten(other)) {
            return partly(one, other);
        }
        if (wrote(other) && notWritten(one)) {
            return partly(other, one);
        }
        return rank(other) < rank(one) ? other : one;
    }

    private static boolean wrote(final CommandWritten written) {
        return written instanceof CommandWritten.Done || written instanceof CommandWritten.Partly;
    }

    private static boolean notWritten(final CommandWritten written) {
        return written instanceof CommandWritten.Failed
                || written instanceof CommandWritten.Conflict
                || written instanceof CommandWritten.NotSent;
    }

    /** A command written in one batch and not in another, with why the other was not. */
    private static CommandWritten partly(final CommandWritten wrote, final CommandWritten not) {
        if (wrote instanceof CommandWritten.Partly already) {
            return already;
        }
        final RuntimeException why =
                switch (not) {
                    case CommandWritten.Failed failed -> failed.why();
                    case CommandWritten.Conflict conflict ->
                            new IllegalStateException(
                                    "A batch of the command met a change at "
                                            + conflict.places()
                                            + ".");
                    default -> new IllegalStateException("A batch of the command was not sent.");
                };
        return new CommandWritten.Partly(
                wrote.command(),
                why,
                wrote instanceof CommandWritten.Done done ? done.created() : null);
    }

    private static int rank(final CommandWritten written) {
        for (int i = 0; i < WORST_FIRST.size(); i++) {
            if (WORST_FIRST.get(i).isInstance(written)) {
                return i;
            }
        }
        throw new IllegalStateException("No rank for " + written);
    }
}
