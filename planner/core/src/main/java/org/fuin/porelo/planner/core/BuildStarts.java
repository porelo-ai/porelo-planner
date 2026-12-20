package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.WorkRun.Record;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * Reads and writes in the work record where an author's offer starts whose issue was built before:
 * again in the task of that build, or as a new task from main.
 */
final class BuildStarts {

    /** The refusal's parameter naming what became of the pull request of an issue's last build. */
    static final String PULL_REQUEST = "pullRequest";

    /** The asks a wait for an issue's pull request makes, and the next decision takes back. */
    private static final Set<String> WAITS =
            Set.of(WorkRun.PLACE_UNREADABLE, WorkRun.PLACE_CHANGED);

    private final Record record;
    private final Consumer<Draft> told;
    private final Supplier<Board> boards;

    /**
     * @param record the work record
     * @param told takes a saved run whose issues ask the person, to say why
     * @param boards reads the board
     */
    BuildStarts(final Record record, final Consumer<Draft> told, final Supplier<Board> boards) {
        this.record = record;
        this.told = told;
        this.boards = boards;
    }

    /**
     * An offer whose place is decided before its Start.
     *
     * @param run its run
     * @param offer the offer
     * @param builds the last build of each of its issues that has one, by issue
     * @param atGate whether it goes on at its task's push that waits at the gate, so only another
     *     rework of that task holds it back
     */
    record Subject(Run run, Offer offer, Map<String, IssueBuild> builds, boolean atGate) {

        /** The tasks that built its issues last. */
        Set<String> tasks() {
            final Set<String> tasks = new LinkedHashSet<>();
            builds.values().forEach(build -> tasks.add(build.task()));
            return tasks;
        }

        /** Whether one task built all its issues last. */
        boolean ofOneTask() {
            return tasks().size() == 1 && builds.keySet().containsAll(offer.binding().issues());
        }
    }

    /**
     * Finds an offer whose place is to be decided: an author's, not started and not sent to Start,
     * of an issue that was built before.
     *
     * @param snapshot the record
     * @param id the offer's id
     * @return the offer, or null where it starts as it stands
     */
    static @Nullable Subject subject(final Snapshot snapshot, final String id) {
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                if (offer.id().equals(id)) {
                    return subject(snapshot, run, offer);
                }
            }
        }
        return null;
    }

    private static @Nullable Subject subject(
            final Snapshot snapshot, final Run run, final Offer offer) {
        final Claim claim = offer.claim();
        if (!offer.status().equals("OFFERED")
                || offer.startRefusal() != null
                || claim != null && claim.startSent()) {
            return null;
        }
        final Map<String, IssueBuild> builds = kept(snapshot, run, offer);
        if (builds.isEmpty()) {
            return null;
        }
        final RunPlace place = offer.arguments().place();
        return new Subject(run, offer, builds, place != null && place.gatePush() != null);
    }

    /** The last build of each of an author's issues an offer goes on with, empty for none. */
    private static Map<String, IssueBuild> kept(
            final Snapshot snapshot, final Run run, final Offer offer) {
        final RunPlace place = offer.arguments().place();
        if (!ReportIntake.author(offer)
                || place != null && (!offer.arguments().again() || place.pullRequest() != null)) {
            return Map.of();
        }
        final Map<String, IssueBuild> builds = new LinkedHashMap<>();
        for (final String issue : offer.binding().issues()) {
            final IssueBuild build = IssueBuilds.of(snapshot, issue, offer.binding().repository());
            final IssuePlace waits = place == null ? null : run.places().get(issue);
            if (waits != null && (build == null || !build.task().equals(waits.task()))) {
                // The offer goes on where its issue's work waits, whatever built the issue since.
                builds.put(
                        issue,
                        new IssueBuild(
                                waits.authorRuns().getLast(),
                                waits.task(),
                                offer.binding().repository(),
                                List.of(),
                                null,
                                false));
            } else if (build != null) {
                builds.put(issue, build);
            }
        }
        return builds;
    }

    /**
     * Whether an issue's offer waits for what became of the pull request of its last build, so its
     * ask ends with that decision alone.
     */
    static boolean decides(final Snapshot snapshot, final Run run, final String issue) {
        return run.offers().stream()
                .filter(offer -> offer.binding().issues().contains(issue))
                .anyMatch(offer -> subject(snapshot, run, offer) != null);
    }

    /**
     * What an offer asks for that the task of its issues' last build cannot change to, since a task
     * keeps the agent, model and effort it was made with and takes an order only where nobody
     * attends it. What the person was shown first and left as it was is no choice of theirs, so the
     * task goes on with its own.
     *
     * @param subject the offer, whose issues one task built
     * @return why the person is asked, or null where the task goes on
     */
    @Nullable String notItsTasks(final Subject subject) {
        final Offer offer = subject.offer();
        final WorkOrder.Task asked = offer.arguments();
        final String task = subject.tasks().iterator().next();
        final List<String> other = new ArrayList<>();
        if (!asked.mode().equals("UNATTENDED")) {
            other.add(asked.mode().equals("AGENT") ? "to run attended" : "to run as a shell");
        }
        final WorkOrder.@Nullable Task made = made(task);
        final WorkRule rule = offer.binding().rule();
        final List<Choice> shown = shown(subject);
        final boolean first = afterItsReading(subject) && firstOf(rule, asked);
        final boolean proposed =
                first
                        || shown.stream()
                                .anyMatch(
                                        choice ->
                                                asked.agent().equals(choice.agent())
                                                        && asked.model().equals(choice.model()));
        final boolean its =
                made != null
                        && asked.agent().equals(made.agent())
                        && asked.model().equals(made.model());
        if (!proposed && !its) {
            other.add(
                    "the agent "
                            + asked.agent()
                            + (asked.model().isBlank() ? "" : " with the model " + asked.model()));
        }
        final String effort = asked.effort();
        if (effort != null
                && shown.stream().noneMatch(choice -> effort.equals(choice.effort()))
                && (made == null || !effort.equals(made.effort()))) {
            other.add("the effort " + effort);
        }
        return other.isEmpty()
                ? null
                : "the rework asks for "
                        + String.join(" and ", other)
                        + ", which task "
                        + task
                        + " that built it cannot change to; a start of yours begins a new task from"
                        + " main, without the work already built";
    }

    /**
     * What an order may have been shown with first: the rule's choice for the offer's own issues,
     * and for all that were ordered with them in its repository, which the order proposes one
     * choice for and which start apart by the task that built each.
     */
    private List<Choice> shown(final Subject subject) {
        final Offer offer = subject.offer();
        final NextStep.Binding binding = offer.binding();
        final Set<String> together = new LinkedHashSet<>();
        for (final Offer each : subject.run().offers()) {
            if (each.binding().repository().equals(binding.repository())
                    && each.binding().state().equals(binding.state())) {
                together.addAll(each.arguments().issues());
            }
        }
        final Board board = boards.get();
        return java.util.stream.Stream.of(offer.arguments().issues(), together)
                .map(
                        issues ->
                                Choice.of(
                                        binding.state(),
                                        binding.rule(),
                                        board,
                                        issues.stream()
                                                .flatMap(id -> board.issue(id).stream())
                                                .toList()))
                .toList();
    }

    /**
     * Whether an order names the first agent of its rule with its model, which the dialog of a
     * stopped reading shows whatever the risk.
     */
    private static boolean firstOf(final WorkRule rule, final WorkOrder.Task asked) {
        final Map.Entry<String, String> first = rule.models().entrySet().iterator().next();
        return asked.agent().equals(first.getKey()) && asked.model().equals(first.getValue());
    }

    /** Whether an offer follows a reading of its issues in its run, so no order of it was shown. */
    private static boolean afterItsReading(final Subject subject) {
        final Offer offer = subject.offer();
        return subject.run().offers().stream()
                .anyMatch(
                        each ->
                                each.binding().reading()
                                        && each.status().equals("ENDED")
                                        && each.binding().issues().stream()
                                                .anyMatch(offer.binding().issues()::contains));
    }

    /** The order a task was made with, or null where no run holds its first offer any more. */
    private WorkOrder.@Nullable Task made(final String task) {
        return record.latest().runs().values().stream()
                .flatMap(run -> run.offers().stream())
                .filter(offer -> task.equals(offer.task()) && !offer.arguments().again())
                .map(Offer::arguments)
                .findFirst()
                .orElse(null);
    }

    /**
     * Keeps on an offer that it starts again in the task of its issues' last build, at that task's
     * own pull request.
     *
     * @param judged the offer as it was judged
     * @param address the pull request's address, or null where Porelo named none
     * @return the offer as kept, or null where the record changed since
     */
    @Nullable Offered goesOn(final Subject judged, final @Nullable String address) {
        return decided(
                judged,
                (now, draft, builds) -> {
                    final Offer offer = judged.offer();
                    if (!RunPlace.own().equals(offer.arguments().place())) {
                        draft.set(
                                RunSaves.withArguments(
                                        offer, offer.arguments().again(RunPlace.own())));
                    }
                    now.builds()
                            .forEach(
                                    (issue, build) -> {
                                        builds.put(
                                                issue,
                                                (address == null ? build : build.at(address))
                                                        .awaiting(null));
                                        final IssuePlace place = draft.places.get(issue);
                                        if (place == null || !place.task().equals(build.task())) {
                                            draft.places.remove(issue);
                                            // No kept place names its task, so no read of one
                                            // serves it.
                                            draft.placeOffers.remove(offer.id());
                                        }
                                    });
                });
    }

    /**
     * Keeps on an offer that it starts as a new task from main: the work of its issues' last build
     * waits nowhere any more.
     *
     * @param judged the offer as it was judged
     * @return the offer as kept, or null where the record changed since
     */
    @Nullable Offered startsAnew(final Subject judged) {
        return asNewTask(judged, build -> build.awaiting(null));
    }

    /**
     * Keeps on an offer that it starts as a new task in the open pull request of its issues' last
     * build, whose task is gone or whose branch holds a commit of somebody else.
     *
     * @param judged the offer as it was judged
     * @param address the pull request's address
     * @return the offer as kept, or null where the record changed since
     */
    @Nullable Offered goesOnIn(final Subject judged, final String address) {
        return asNewTask(judged, build -> build.at(address).awaiting(judged.offer().id()));
    }

    private @Nullable Offered asNewTask(
            final Subject judged, final UnaryOperator<IssueBuild> kept) {
        return decided(
                judged,
                (now, draft, builds) -> {
                    now.builds()
                            .forEach(
                                    (issue, build) -> {
                                        final IssueBuild next = kept.apply(build);
                                        if (!next.equals(build)) {
                                            builds.put(issue, next);
                                        }
                                    });
                    final Offer offer = judged.offer();
                    WorkOrder.Task task = offer.arguments();
                    if (task.place() != null) {
                        task = task.standing(task.lead(), false, null);
                        draft.placeOffers.remove(offer.id());
                    }
                    if (!task.equals(offer.arguments())) {
                        draft.set(RunSaves.withArguments(offer, task));
                    }
                    now.builds()
                            .forEach(
                                    (issue, build) -> {
                                        final IssuePlace place = draft.places.get(issue);
                                        if (place != null && place.task().equals(build.task())) {
                                            draft.places.remove(issue);
                                        }
                                    });
                });
    }

    /**
     * What a decision changes of an offer's run and of the last builds, as they stand when it is
     * written: what was written of them since the offer was judged stays.
     */
    private interface Change {
        void in(Subject now, Draft draft, Map<String, IssueBuild> builds);
    }

    /** Writes a decision where it changes anything and ends the asks made while it was open. */
    private @Nullable Offered decided(final Subject judged, final Change change) {
        final String id = judged.offer().id();
        final Function<Snapshot, @Nullable Snapshot> next =
                snapshot -> {
                    final Subject now = subject(snapshot, id);
                    if (now == null
                            || now.run().pending() != null
                            || !now.offer().equals(judged.offer())
                            || !now.tasks().equals(judged.tasks())) {
                        return null;
                    }
                    final Draft draft = new Draft(now.run());
                    final Map<String, IssueBuild> builds = new LinkedHashMap<>(snapshot.builds());
                    change.in(now, draft, builds);
                    now.offer()
                            .binding()
                            .issues()
                            .forEach(
                                    issue ->
                                            draft.progress.computeIfPresent(
                                                    issue,
                                                    (key, p) ->
                                                            p.needsYou()
                                                                            && WAITS.contains(
                                                                                    p.reason())
                                                                    ? p.settled()
                                                                    : p));
                    final Run run = draft.freeze();
                    return run.equals(now.run()) && builds.equals(snapshot.builds())
                            ? snapshot
                            : RunSaves.replace(snapshot, run).withBuilds(builds);
                };
        final Snapshot latest = record.latest();
        final Snapshot same = next.apply(latest);
        final Snapshot kept =
                same == latest
                        ? latest
                        : record.locked(
                                session -> {
                                    final Snapshot snapshot = session.read();
                                    final Snapshot changed = next.apply(snapshot);
                                    if (changed != null && changed != snapshot) {
                                        session.write(changed);
                                    }
                                    return changed;
                                });
        if (kept == null) {
            return null;
        }
        return kept.runs().values().stream()
                .flatMap(run -> run.offers().stream())
                .filter(offer -> offer.id().equals(id))
                .map(offer -> new Offered(offer.id(), offer.arguments()))
                .findFirst()
                .orElse(null);
    }

    /**
     * Keeps an offer waiting and asks the person why, once for each reason; what it took on the
     * board goes back meanwhile.
     *
     * @param offer the offer's id
     * @param reason the reason its issues ask with
     * @param why one line why
     */
    void waits(final String offer, final String reason, final String why) {
        ends(
                offer,
                (draft, now) -> {
                    for (final String issue : now.offer().binding().issues()) {
                        final NextStep.Progress p = draft.progress.get(issue);
                        if (p != null && asks(p) && !(p.needsYou() && p.reason().equals(reason))) {
                            draft.progress.put(issue, p.attention(reason));
                            draft.unavailable.put(issue, why);
                        }
                    }
                    final Claim claim = now.offer().claim();
                    if (claim != null && !claim.owedBack()) {
                        draft.set(now.offer().withClaim(claim.owed()));
                    }
                });
    }

    /**
     * Ends an offer without its Start and asks the person, who may start the issue again, which
     * then begins from main.
     *
     * @param offer the offer's id
     * @param became what became of the pull request, for the screen
     * @param why one line why
     */
    void refuses(final String offer, final String became, final String why) {
        ends(
                offer,
                (draft, now) -> {
                    draft.set(
                            StartTakes.notStarted(
                                    RunSaves.withStatus(now.offer(), "VOID"),
                                    StartRefusal.clipped(
                                            OfferStarts.NOT_STARTED,
                                            Map.of(PULL_REQUEST, became),
                                            why)));
                    for (final String issue : now.offer().binding().issues()) {
                        final NextStep.Progress p = draft.progress.get(issue);
                        if (p != null && asks(p)) {
                            draft.unavailable(issue, p, "its start was not made: " + why);
                        }
                    }
                });
    }

    /**
     * The issues of one start, apart by the task that built each last, so no two kept tasks share
     * one offer; those never built go together.
     *
     * @param snapshot the record
     * @param repository the repository the start works in
     * @param issues the issues
     * @return the groups, each in the issues' order
     */
    static List<List<String>> apart(
            final Snapshot snapshot, final String repository, final List<String> issues) {
        final Map<String, List<String>> groups = new LinkedHashMap<>();
        for (final String issue : issues) {
            final IssueBuild build = IssueBuilds.of(snapshot, issue, repository);
            groups.computeIfAbsent(build == null ? "" : build.task(), task -> new ArrayList<>())
                    .add(issue);
        }
        return groups.isEmpty() ? List.of(issues) : List.copyOf(groups.values());
    }

    /**
     * The tasks whose work landed and waits on the board at a pull request whose address no build
     * names: each issue's last build while its issue is not closed.
     *
     * @return the tasks
     */
    Set<String> unaddressed() {
        final Board board = boards.get();
        final Set<String> tasks = new LinkedHashSet<>();
        record.latest()
                .builds()
                .forEach(
                        (issue, build) -> {
                            if (build.pullRequest() == null
                                    && !build.landed().isEmpty()
                                    && board.issue(issue)
                                            .map(
                                                    i ->
                                                            !board.workflow()
                                                                    .closed()
                                                                    .contains(i.state()))
                                            .orElse(false)) {
                                tasks.add(build.task());
                            }
                        });
        return tasks;
    }

    /**
     * Keeps the address of the pull request that holds a task's work with each last build of it.
     *
     * @param task the task
     * @param address the address
     */
    void addressed(final String task, final String address) {
        record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    final Map<String, IssueBuild> builds = new LinkedHashMap<>(snapshot.builds());
                    builds.replaceAll(
                            (issue, build) ->
                                    build.task().equals(task) ? build.at(address) : build);
                    if (builds.equals(snapshot.builds())) {
                        return false;
                    }
                    session.write(
                            snapshot.withBuilds(builds).withGeneration(snapshot.generation() + 1));
                    return true;
                });
    }

    /** Whether an issue asks nobody yet, or only what a wait of its offer asks. */
    private static boolean asks(final NextStep.Progress p) {
        return !p.needsYou()
                || WAITS.contains(p.reason())
                || p.reason().equals(WorkRun.NO_CERTIFIED_KEY);
    }

    /** What becomes of a run whose offer does not start. */
    private interface End {
        void in(Draft draft, Subject now);
    }

    private void ends(final String offer, final End end) {
        final List<Draft> written = new ArrayList<>();
        record.locked(
                session -> {
                    final Snapshot snapshot = session.read();
                    final Subject now = subject(snapshot, offer);
                    if (now == null || now.run().pending() != null) {
                        return false;
                    }
                    final Draft draft = new Draft(now.run());
                    end.in(draft, now);
                    final Run run = draft.freeze();
                    if (run.equals(now.run())) {
                        return false;
                    }
                    session.write(RunSaves.replace(snapshot, run));
                    written.add(draft);
                    return true;
                });
        written.forEach(told);
    }

    /**
     * The last builds once a person starts issues again whose last offer was ended since its pull
     * request is closed or cannot be told: that start is the decision to begin anew.
     *
     * @param snapshot the record
     * @param old the run the start replaces, or null for none
     * @param issues the issues started
     * @return the builds
     */
    static Map<String, IssueBuild> leftBehind(
            final Snapshot snapshot, final @Nullable Run old, final List<String> issues) {
        final Map<String, IssueBuild> builds = new LinkedHashMap<>(snapshot.builds());
        if (old == null) {
            return builds;
        }
        for (final String issue : issues) {
            final Offer last =
                    old.offers().stream()
                            .filter(offer -> offer.binding().issues().contains(issue))
                            .reduce((earlier, later) -> later)
                            .orElse(null);
            final StartRefusal why = last == null ? null : last.startRefusal();
            final IssueBuild build = IssueBuilds.of(snapshot, issue);
            if (build != null && why != null && why.parameters().containsKey(PULL_REQUEST)) {
                builds.put(issue, build.leftBehind());
            }
        }
        return builds;
    }

    /**
     * Whether a task works now other than for the offer given, started or about to be: an offer of
     * it at work, one sent to Start, one let go to its Start in this life of the planner, or a run
     * the person started by hand where its work waits.
     *
     * @param snapshot the record
     * @param task the task
     * @param but the offer left out
     * @param let the task of each offer let go to its Start, by offer
     * @return true while it does
     */
    static boolean busy(
            final Snapshot snapshot,
            final String task,
            final String but,
            final Map<String, String> let) {
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                if (offer.id().equals(but)) {
                    continue;
                }
                if (offer.status().equals("STARTED") && task.equals(offer.task())) {
                    return true;
                }
                if (offer.status().equals("OFFERED")
                        && offer.startRefusal() == null
                        && !run.stopped()
                        && !run.halted()
                        && (task.equals(let.get(offer.id()))
                                || sentTo(snapshot, run, offer, task))) {
                    return true;
                }
            }
            for (final Map.Entry<String, IssuePlace> place : run.places().entrySet()) {
                if (place.getValue().task().equals(task)
                        && ReadingPlaces.againAt(run, place.getKey(), null)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether an offer's Start was sent for the task given and its answer is not kept yet. */
    private static boolean sentTo(
            final Snapshot snapshot, final Run run, final Offer offer, final String task) {
        final Claim claim = offer.claim();
        return claim != null
                && claim.startSent()
                && kept(snapshot, run, offer).values().stream()
                        .anyMatch(
                                build ->
                                        Objects.equals(build.task(), task)
                                                && (offer.arguments().place() != null
                                                        || offer.id().equals(build.next())));
    }
}
