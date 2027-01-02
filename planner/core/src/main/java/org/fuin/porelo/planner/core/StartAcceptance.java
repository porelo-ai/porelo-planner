package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.PassOver;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * What a Start accepts, judged by the run's recorded work and the tracker's waits: the order and
 * proposal, the issues held back and what they wait on. The tracker is asked of the waits before
 * the work record is held, and the answer counts only for the issues asked for, as they stood then.
 * It reads the store's waits alone and depends on nothing that saves a run.
 */
final class StartAcceptance {

    private final PlanningStore store;

    StartAcceptance(final PlanningStore store) {
        this.store = store;
    }

    /**
     * The issues the story's run raised with the reason a row's Start passes over: {@code
     * passOver}'s reason, or for a proposal, which writes nothing, any reason a Start may pass
     * over.
     */
    static Set<String> raised(
            final Snapshot snapshot, final String key, final @Nullable PassOver passOver) {
        final Run run = snapshot.runs().get(key);
        if (run == null) {
            return Set.of();
        }
        final Set<String> raised = new HashSet<>();
        run.issues()
                .forEach(
                        (id, progress) -> {
                            if (progress.needsYou()
                                    && !ReportedTasks.readingStopped(progress)
                                    && (passOver == null
                                            ? WorkRun.PASSABLE.contains(progress.reason())
                                            : progress.reason().equals(passOver.reason()))) {
                                raised.add(id);
                            }
                        });
        return Set.copyOf(raised);
    }

    static WorkProposal.RunningWork running(
            final Snapshot snapshot, final String key, final Set<String> again) {
        return new WorkProposal.RunningWork() {
            /** The run judged for the story: the one under the key, of its story or another. */
            private String keyOf(final String story) {
                return story.equals(RunKeys.story(key)) ? key : story;
            }

            /** Supplies the issues a raised row's Start works again where they stand. */
            @Override
            public Set<String> again(final String story) {
                return again;
            }

            /** Supplies why another story's run keeps an issue it began. */
            @Override
            public Optional<String> elsewhere(final String story, final String issue) {
                return RunGuards.elsewhere(snapshot, keyOf(story), issue);
            }

            /** Supplies the task of the issue's last build. */
            @Override
            public Optional<String> builtIn(final String issue) {
                return Optional.ofNullable(IssueBuilds.of(snapshot, issue)).map(IssueBuild::task);
            }

            /** Supplies actual task activity rather than workflow-state guesses. */
            @Override
            public List<String> tasks(final String story) {
                final Run run = snapshot.runs().get(keyOf(story));
                return run == null
                        ? List.of()
                        : run.offers().stream()
                                .filter(o -> o.status().equals("STARTED"))
                                .map(o -> String.valueOf(o.task()))
                                .toList();
            }

            /** Reuses a live main as the project's coordinator. */
            @Override
            public boolean coordinatorActive() {
                return snapshot.runs().values().stream()
                        .flatMap(run -> run.offers().stream())
                        .anyMatch(
                                offer ->
                                        offer.status().equals("STARTED") && offer.binding().lead());
            }
        };
    }

    /**
     * Refuses a Start naming a run that is not the one standing, before anything else about the run
     * is judged, so another run's id always reads as a changed run.
     */
    static void standing(final String story, final @Nullable Run run, final Start start) {
        final String replaces = start.replaces();
        if (replaces != null && (run == null || !run.id().equals(replaces))) {
            throw WorkRefusal.runChanged(
                    story, "The run a Start replaces is not the one standing.");
        }
        final PassOver passOver = start.passOver();
        if (passOver != null && (run == null || !run.id().equals(passOver.run()))) {
            throw WorkRefusal.runChanged(story, "The run passed over is not the one standing.");
        }
    }

    /**
     * What a Start accepts: its order and proposal, the issues the run holds back, the blockers
     * each issue comes after in its own task, and what each issue held back by a wait waits on.
     */
    record Accepted(
            WorkOrder order,
            WorkProposal proposal,
            List<String> heldBack,
            Map<String, List<String>> after,
            @Nullable String waiting) {}

    /**
     * What the tracker answered of the waits of the issues a Start would offer, asked with the work
     * record free.
     *
     * @param asked the issues asked for, each with the version it stood at
     * @param now the waits the tracker named, by issue
     */
    record Waits(Map<String, Version> asked, Map<String, List<Wait>> now) {

        /** Nothing was asked. */
        static final Waits NONE = new Waits(Map.of(), Map.of());

        /** Whether the answer covers each of the issues as the board shows it. */
        private boolean covers(final Board board, final List<String> issues) {
            return issues.stream()
                    .allMatch(
                            id ->
                                    board.issue(id)
                                            .filter(i -> i.version().equals(asked.get(id)))
                                            .isPresent());
        }
    }

    /**
     * Asks the tracker what the issues a Start would offer wait on now; other work than the
     * building rule's asks nothing. Never called while the work record is held.
     */
    Waits ask(
            final Board board,
            final Work work,
            final String story,
            final String to,
            final WorkOrder.Decision asked,
            final Start start,
            final WorkProposal.RunningWork again) {
        if (!WorkProposal.blockersHold(board, work, to)) {
            return Waits.NONE;
        }
        final Release release = release(board, work, story, to, asked, start, again);
        if (release.waitsWhole()) {
            return Waits.NONE;
        }
        final List<String> offered =
                proposed(
                        WorkProposal.propose(
                                release.board(),
                                work,
                                story,
                                to,
                                again,
                                release.decision().issues()));
        final Map<String, Version> versions = new LinkedHashMap<>();
        offered.forEach(id -> board.issue(id).ifPresent(i -> versions.put(id, i.version())));
        return new Waits(versions, store.waitsNow(offered));
    }

    /**
     * Accepts a Start and proposes its work, judging a Start into the building rule by its offered
     * issues' waits as the tracker answered them: a wait the board holds as done may have opened
     * again since it was read. A Start of the story's own issues leaves behind each issue whose
     * wait holds, holds it back with the issues a blocker holds back, and starts the others; it is
     * refused, naming what they wait on, when every offered issue waits, when the person named the
     * issues, when the work left is not the offered work without them, or when the person's choices
     * do not fit the work left, never changed unasked. Other work takes a waiting issue like any
     * other.
     *
     * <p>The release of a plan names the plan's issues for a run that starts by itself, with nobody
     * there to start the rest later: it gives an issue to the task of its blockers where all of
     * them go into that one, holds back each other one that only a blocker or a wait holds and
     * starts the rest, none where all of them wait.
     *
     * @return what is accepted, or null where an offered issue was not asked for as it stands, so
     *     the tracker is asked again before the Start is judged
     */
    @Nullable Accepted accepted(
            final Board board,
            final Work work,
            final String story,
            final String to,
            final WorkOrder.Decision asked,
            final Start start,
            final WorkProposal.RunningWork again,
            final Waits waits) {
        final Release release = release(board, work, story, to, asked, start, again);
        if (release.waitsWhole()) {
            return waitingWhole(board, work, story, to, again, release.waiting(), null);
        }
        final WorkOrder.Decision decision = release.decision();
        final WorkOrder order = WorkOrder.accept(release.board(), work, story, to, decision, again);
        final WorkProposal proposal =
                WorkProposal.propose(release.board(), work, story, to, again, decision.issues());
        final List<String> offered = proposed(proposal);
        final boolean held = WorkProposal.blockersHold(board, work, to);
        if (held && !waits.covers(board, offered)) {
            return null;
        }
        final List<Issue> waiting = held ? judged(board, offered, waits.now()) : List.of();
        if (waiting.isEmpty()) {
            return new Accepted(
                    order,
                    proposal,
                    released(start, decision)
                            ? release.waiting()
                            : heldBack(board, work, to, proposal),
                    release.after(),
                    null);
        }
        final String words = WorkProposal.waiting(board, waiting);
        final WorkRefusal refused =
                WorkRefusal.notAllowed(WorkProposal.story(board, story).state(), to, words);
        final Set<String> behind = new HashSet<>();
        waiting.forEach(issue -> behind.add(issue.id()));
        final List<String> left = offered.stream().filter(id -> !behind.contains(id)).toList();
        final Board now = with(board, waiting);
        if (released(start, decision)) {
            // What comes after a waiting issue in its task waits with it.
            final Release rest = release(now, work, story, to, asked, start, again);
            if (rest.waitsWhole()) {
                return waitingWhole(now, work, story, to, again, rest.waiting(), words);
            }
            return new Accepted(
                    WorkOrder.accept(rest.board(), work, story, to, rest.decision(), again),
                    WorkProposal.propose(
                            rest.board(), work, story, to, again, rest.decision().issues()),
                    rest.waiting(),
                    rest.after(),
                    words);
        }
        if (decision.issues() != null || left.isEmpty()) {
            throw refused;
        }
        final WorkProposal rest = WorkProposal.propose(now, work, story, to, again, null);
        final List<String> heldBack = heldBack(now, work, to, rest);
        // The person saw the offered work; work that stood behind the waiting issues is not it.
        if (!new HashSet<>(proposed(rest)).equals(new HashSet<>(left))
                || !heldBack.containsAll(behind)) {
            throw refused;
        }
        final WorkOrder narrowed;
        try {
            narrowed = WorkOrder.accept(now, work, story, to, without(decision, behind), again);
        } catch (final WorkRefusal unfit) {
            // What the person chose for the offered work, such as an agent offered only for the
            // risk a waiting issue raised, may not fit the work left; it is refused for the wait.
            throw refused;
        }
        return new Accepted(narrowed, rest, heldBack, Map.of(), words);
    }

    /** Whether a Start is a plan's release, which names the plan's issues of one story. */
    private static boolean released(final Start start, final WorkOrder.Decision decision) {
        return start.into() != null && decision.issues() != null;
    }

    /**
     * What a plan's release makes of the issues it names.
     *
     * @param board the board without the links between issues of one task, to judge the rest on
     * @param decision the choices for the issues that start, each after its blockers
     * @param waiting the issues that wait in the run
     * @param after the blockers each issue comes after in its own task
     */
    private record Release(
            Board board,
            WorkOrder.Decision decision,
            List<String> waiting,
            Map<String, List<String>> after) {

        /** Whether no issue named starts, as each of them waits. */
        private boolean waitsWhole() {
            final List<String> named = decision.issues();
            return !waiting.isEmpty() && named != null && named.isEmpty();
        }
    }

    /**
     * Judges what a plan's release names for its building work: which issues start, which of them
     * in the task of their own blockers, and which only a blocker or a wait holds back. Only an
     * issue of the story that stands where the rule takes from, is an agent's and is held by
     * nothing of its own and by no other run is judged; any other is left to the order, which
     * refuses it. Any other Start stays as it is.
     */
    private static Release release(
            final Board board,
            final Work work,
            final String story,
            final String to,
            final WorkOrder.Decision asked,
            final Start start,
            final WorkProposal.RunningWork again) {
        final List<String> named = asked.issues();
        final WorkRule rule = named == null ? null : building(board, work, to);
        if (named == null || rule == null || !released(start, asked)) {
            return new Release(board, asked, List.of(), Map.of());
        }
        final Story of = WorkProposal.story(board, story);
        final List<Issue> judged =
                named.stream()
                        .filter(id -> board.twice(id).isEmpty())
                        .flatMap(id -> board.issue(id).stream())
                        .filter(issue -> waitsToBeBuilt(of, rule, issue))
                        .filter(
                                issue ->
                                        WorkProposal.heldForItself(board, issue).isEmpty()
                                                && again.elsewhere(story, issue.id()).isEmpty())
                        .toList();
        final Map<String, List<String>> starts = SharedTask.of(board, judged, again);
        final Map<String, List<String>> after = new LinkedHashMap<>(starts);
        after.values().removeIf(List::isEmpty);
        final List<String> waiting =
                judged.stream().map(Issue::id).filter(id -> !starts.containsKey(id)).toList();
        final WorkOrder.Decision left = without(asked, Set.copyOf(waiting));
        if (after.isEmpty()) {
            return new Release(board, left, waiting, after);
        }
        final List<String> order = List.copyOf(starts.keySet());
        return new Release(
                with(
                        board,
                        judged.stream()
                                .filter(issue -> after.containsKey(issue.id()))
                                .map(
                                        issue ->
                                                SharedTask.without(
                                                        issue,
                                                        after.getOrDefault(issue.id(), List.of())))
                                .toList()),
                new WorkOrder.Decision(
                        left.mode(),
                        left.seen(),
                        left.repositories(),
                        left.comment(),
                        left.readingRounds(),
                        left.issueReadingRounds(),
                        named.stream()
                                .filter(id -> !waiting.contains(id))
                                .sorted(java.util.Comparator.comparingInt(order::indexOf))
                                .toList(),
                        left.findings(),
                        left.analysis()),
                waiting,
                after);
    }

    /**
     * Whether an issue is the story's or a sub-issue of one of its issues, an agent's, and stands
     * where the rule takes from, whatever holds it back there.
     */
    static boolean waitsToBeBuilt(final Story story, final WorkRule rule, final Issue issue) {
        return (story.issues().contains(issue.id())
                        || issue.parent() != null && story.issues().contains(issue.parent()))
                && rule.from().contains(issue.state())
                && issue.worker() != Worker.MANUAL;
    }

    /** A release's run that only waits: no task, each issue held back until it is free. */
    private static Accepted waitingWhole(
            final Board board,
            final Work work,
            final String story,
            final String to,
            final WorkProposal.RunningWork again,
            final List<String> held,
            final @Nullable String waiting) {
        final Story of = WorkProposal.story(board, story);
        // A warning on the story holds its issues whatever they wait on.
        BoardHolds.unlessFree(board, story, of.state(), to);
        final List<String> active = List.copyOf(again.tasks(story));
        if (!active.isEmpty()) {
            throw WorkRefusal.workRunning(story, active);
        }
        return new Accepted(
                new WorkOrder(board.revision(), List.of(), List.of()),
                new WorkProposal(
                        WorkProposal.rule(board, work, of, to, held).modes(),
                        List.of(),
                        again.coordinatorActive() ? "TELL" : "START",
                        "",
                        2,
                        List.of(),
                        board.revision(),
                        List.of()),
                held,
                Map.of(),
                waiting);
    }

    /**
     * What a plan's release would order of the issues it names.
     *
     * @param proposal the work that starts, of no repository where every issue waits
     * @param waiting the issues only a blocker or a wait holds back
     */
    record Planned(WorkProposal proposal, List<String> waiting) {}

    /**
     * Splits the issues a plan's release names as its order will, judged on the board alone.
     *
     * @throws WorkRefusal where the order would be refused
     */
    static Planned planned(
            final Board board,
            final Work work,
            final String story,
            final String to,
            final String mode,
            final List<String> issues) {
        final WorkProposal.RunningWork none = each -> List.of();
        final Release release =
                release(
                        board,
                        work,
                        story,
                        to,
                        new WorkOrder.Decision(
                                mode, Basis.of(board), null, "", null, null, issues, null),
                        Start.into("draft"),
                        none);
        return new Planned(
                release.waitsWhole()
                        ? waitingWhole(board, work, story, to, none, release.waiting(), null)
                                .proposal()
                        : WorkProposal.propose(
                                release.board(),
                                work,
                                story,
                                to,
                                none,
                                release.decision().issues()),
                release.waiting());
    }

    /** The issues a proposal offers, in its repositories' order. */
    private static List<String> proposed(final WorkProposal proposal) {
        final List<String> offered = new ArrayList<>();
        proposal.repositories().forEach(repository -> offered.addAll(repository.issues()));
        return offered;
    }

    /**
     * The issues named whose waits hold as the tracker answered, each with those waits; an issue
     * the answer names no waits for is judged by what the board holds.
     */
    static List<Issue> judged(
            final Board board, final List<String> issues, final Map<String, List<Wait>> now) {
        final List<Issue> waiting = new ArrayList<>();
        for (final String id : issues) {
            final Issue issue = board.issue(id).orElseThrow();
            final List<Wait> named = now.get(id);
            final List<Wait> waits = named == null ? issue.waitsOn() : named;
            if (waits.stream().anyMatch(Wait::holds)) {
                waiting.add(issue.withWaits(waits));
            }
        }
        return waiting;
    }

    /** The board with the issues given in place of its own. */
    private static Board with(final Board board, final List<Issue> changed) {
        final Map<String, Issue> byId = new LinkedHashMap<>();
        changed.forEach(issue -> byId.put(issue.id(), issue));
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream().map(i -> byId.getOrDefault(i.id(), i)).toList(),
                board.repositories(),
                board.faults(),
                board.tracked(),
                board.unlisted(),
                board.repositoryWarnings(),
                board.takes());
    }

    /**
     * The person's choices without the issues held back: each repository's issues without them, a
     * repository left with none dropped, no reading limit for them, and the issues named without
     * them.
     */
    static WorkOrder.Decision without(final WorkOrder.Decision decision, final Set<String> held) {
        if (held.isEmpty()) {
            return decision;
        }
        final List<WorkProposal.Repository> chosen = decision.repositories();
        final List<WorkOrder.Limit> limits = decision.issueReadingRounds();
        final List<String> named = decision.issues();
        return new WorkOrder.Decision(
                decision.mode(),
                decision.seen(),
                chosen == null
                        ? null
                        : chosen.stream()
                                .map(
                                        r ->
                                                new WorkProposal.Repository(
                                                        r.repository(),
                                                        r.issues().stream()
                                                                .filter(id -> !held.contains(id))
                                                                .toList(),
                                                        r.main()))
                                .filter(r -> !r.issues().isEmpty())
                                .toList(),
                decision.comment(),
                decision.readingRounds(),
                limits == null
                        ? null
                        : limits.stream().filter(l -> !held.contains(l.issue())).toList(),
                named == null ? null : named.stream().filter(id -> !held.contains(id)).toList(),
                null,
                decision.analysis());
    }

    /**
     * The issues a Start of the story's own issues into the building rule holds back by a blocker
     * or a wait not done, among those standing where the rule takes from that an agent works: never
     * one a warning holds, which the person clears, and none under any other rule, which takes a
     * blocked issue like any other.
     */
    static List<String> heldBack(
            final Board board, final Work work, final String to, final WorkProposal proposal) {
        final WorkRule rule = building(board, work, to);
        if (rule == null) {
            return List.of();
        }
        return proposal.held().stream()
                .map(WorkProposal.Held::issue)
                .filter(id -> board.twice(id).isEmpty() && board.holdsWork(id).isEmpty())
                .flatMap(id -> board.issue(id).stream())
                .filter(
                        issue ->
                                rule.from().contains(issue.state())
                                        && issue.worker() != Worker.MANUAL
                                        && !Blockers.openBlockers(board, issue).isEmpty())
                .map(Issue::id)
                .distinct()
                .toList();
    }

    /**
     * The rule of the working state {@code to} when it is the building rule, the one blockers hold
     * work back from, which hands back no result and is no reading's rework; null for any other.
     */
    static @Nullable WorkRule building(final Board board, final Work work, final String to) {
        final WorkRule rule = WorkRules.check(board.workflow(), work).rules().get(to);
        return rule != null
                        && rule.result() == null
                        && rule.blocked() == null
                        && WorkProposal.blockersHold(board, work, to)
                ? rule
                : null;
    }
}
