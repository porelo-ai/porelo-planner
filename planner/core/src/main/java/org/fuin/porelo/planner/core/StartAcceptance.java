package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.core.work.PassOver;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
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
            final Snapshot snapshot, final String story, final @Nullable PassOver passOver) {
        final Run run = snapshot.runs().get(story);
        if (run == null) {
            return Set.of();
        }
        final Set<String> raised = new HashSet<>();
        run.issues()
                .forEach(
                        (id, progress) -> {
                            if (progress.needsYou()
                                    && !progress.rounds().stopped()
                                    && (passOver == null
                                            ? WorkRun.PASSABLE.contains(progress.reason())
                                            : progress.reason().equals(passOver.reason()))) {
                                raised.add(id);
                            }
                        });
        return Set.copyOf(raised);
    }

    static WorkProposal.RunningWork running(final Snapshot snapshot, final Set<String> again) {
        return new WorkProposal.RunningWork() {
            /** Supplies the issues a raised row's Start works again where they stand. */
            @Override
            public Set<String> again(final String story) {
                return again;
            }

            /** Supplies why another story's run keeps an issue it began. */
            @Override
            public Optional<String> elsewhere(final String story, final String issue) {
                return RunGuards.elsewhere(snapshot, story, issue);
            }

            /** Supplies actual task activity rather than workflow-state guesses. */
            @Override
            public List<String> tasks(final String story) {
                final Run run = snapshot.runs().get(story);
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
     * What a Start accepts: its order and proposal, the issues the run holds back, and what each
     * issue held back by a wait waits on.
     */
    record Accepted(
            WorkOrder order,
            WorkProposal proposal,
            List<String> heldBack,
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
            final WorkOrder.Decision decision,
            final WorkProposal.RunningWork again) {
        if (!WorkProposal.blockersHold(board, work, to)) {
            return Waits.NONE;
        }
        final List<String> offered =
                proposed(WorkProposal.propose(board, work, story, to, again, decision.issues()));
        final Map<String, Version> asked = new LinkedHashMap<>();
        offered.forEach(id -> board.issue(id).ifPresent(i -> asked.put(id, i.version())));
        return new Waits(asked, store.waitsNow(offered));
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
     * @return what is accepted, or null where an offered issue was not asked for as it stands, so
     *     the tracker is asked again before the Start is judged
     */
    @Nullable Accepted accepted(
            final Board board,
            final Work work,
            final String story,
            final String to,
            final WorkOrder.Decision decision,
            final WorkProposal.RunningWork again,
            final Waits waits) {
        final WorkOrder order = WorkOrder.accept(board, work, story, to, decision, again);
        final WorkProposal proposal =
                WorkProposal.propose(board, work, story, to, again, decision.issues());
        final List<String> offered = proposed(proposal);
        final boolean held = WorkProposal.blockersHold(board, work, to);
        if (held && !waits.covers(board, offered)) {
            return null;
        }
        final List<Issue> waiting = held ? judged(board, offered, waits.now()) : List.of();
        if (waiting.isEmpty()) {
            return new Accepted(order, proposal, heldBack(board, work, to, proposal), null);
        }
        final String words = WorkProposal.waiting(board, waiting);
        final WorkRefusal refused =
                WorkRefusal.notAllowed(WorkProposal.story(board, story).state(), to, words);
        final Set<String> behind = new HashSet<>();
        waiting.forEach(issue -> behind.add(issue.id()));
        final List<String> left = offered.stream().filter(id -> !behind.contains(id)).toList();
        if (decision.issues() != null || left.isEmpty()) {
            throw refused;
        }
        final Board now = withWaits(board, waiting);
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
        return new Accepted(narrowed, rest, heldBack, words);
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

    /** The board with the issues given in place of its own, each carrying its waits. */
    private static Board withWaits(final Board board, final List<Issue> waiting) {
        final Map<String, Issue> byId = new LinkedHashMap<>();
        waiting.forEach(issue -> byId.put(issue.id(), issue));
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream().map(i -> byId.getOrDefault(i.id(), i)).toList(),
                board.repositories(),
                board.faults(),
                board.owner(),
                board.unlisted(),
                board.repositoryWarnings());
    }

    /**
     * The person's choices without the issues held back: each repository's issues and helpers
     * without them, a repository left with none dropped, no reading limit for them, and the issues
     * named without them.
     */
    static WorkOrder.Decision without(final WorkOrder.Decision decision, final Set<String> held) {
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
                                                        r.main(),
                                                        r.subAgents().stream()
                                                                .filter(
                                                                        a ->
                                                                                !held.contains(
                                                                                        a.issue()))
                                                                .toList()))
                                .filter(r -> !r.issues().isEmpty())
                                .toList(),
                decision.comment(),
                decision.readingRounds(),
                limits == null
                        ? null
                        : limits.stream().filter(l -> !held.contains(l.issue())).toList(),
                named == null ? null : named.stream().filter(id -> !held.contains(id)).toList(),
                null);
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
