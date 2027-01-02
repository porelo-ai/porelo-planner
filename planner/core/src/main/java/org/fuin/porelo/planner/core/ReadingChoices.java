package org.fuin.porelo.planner.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.core.porelo.PlanChat;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.RunKeys;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.WorkInputs;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/**
 * The choice for a stopped reading: rework, one more reading, or review anyway. The person makes
 * it; a running plan makes the rework's by itself while reading rounds are left. The person's save
 * and the offers it makes or defers are planned under the record's lock and landed after it, both
 * through the run's saves, which know nothing of it.
 */
final class ReadingChoices {

    private final PlanningStore store;
    private final ProjectRules rules;
    private final RunSaves saves;

    ReadingChoices(final PlanningStore store, final ProjectRules rules, final RunSaves saves) {
        this.store = store;
        this.rules = rules;
        this.saves = saves;
    }

    /**
     * Records one reading choice before its offers can leave the record lock.
     *
     * @param story the story
     * @param issueId the issue whose reading stopped
     * @param round the round the person saw
     * @param choice the choice
     * @param comment the person's words
     * @param seen the versions the person saw: of the issue, and of every item the choice saves
     * @param rework the settings a rework runs with, null for the Reworking rule's first mode and
     *     model; only a rework takes them
     * @return the run and the offers that follow
     */
    Answer choose(
            final String story,
            final String issueId,
            final int round,
            final ReadingCycle.Choice choice,
            final String comment,
            final Basis seen,
            final NextStep.@Nullable Settings rework) {
        Ids.story(story);
        Ids.issue(issueId);
        WorkInputs.checkedWords(comment);
        if (rework != null && choice != ReadingCycle.Choice.REWORK) {
            throw WorkRefusal.invalidSettings();
        }
        final Chosen chosen =
                saves.locked(
                        session -> {
                            final Snapshot snapshot = saves.read(session);
                            RunGuards.refuseInFlight(snapshot, Set.of(issueId), Set.of(story));
                            final Board board =
                                    NoStoryRuns.with(store.board(), snapshot.runs().values());
                            final Work work = rules.current();
                            final Story found = WorkProposal.story(board, story);
                            NextStep.heldStory(board, story, List.of(issueId))
                                    .ifPresent(
                                            held -> {
                                                throw WorkRefusal.notAllowed(
                                                        found.state(), "", held);
                                            });
                            BoardHolds.unlessFree(board, issueId, "", "");
                            final Issue issue =
                                    board.issue(issueId)
                                            .orElseThrow(
                                                    () -> new StoreException.NoSuchIssue(issueId));
                            if (issue.worker() == Worker.MANUAL) {
                                throw WorkRefusal.notAllowed(
                                        issue.state(),
                                        issue.state(),
                                        "A person works "
                                                + issueId
                                                + ", so no agent's reading or rework starts on"
                                                + " it.");
                            }
                            final @Nullable Run owning = owning(snapshot, board, story, issueId);
                            RunGuards.elsewhere(
                                            snapshot,
                                            owning == null ? story : RunKeys.of(owning),
                                            issueId)
                                    .ifPresent(
                                            why -> {
                                                throw WorkRefusal.notAllowed(
                                                        issue.state(), issue.state(), why);
                                            });
                            final Run run = owning;
                            final NextStep.Progress previous =
                                    run == null ? null : run.issues().get(issueId);
                            if (run == null
                                    || run.stopped()
                                    || run.halted()
                                    || previous == null
                                    || !previous.rounds().stopped()) {
                                throw WorkRefusal.readingNotStopped(issueId);
                            }
                            Edits.unchanged(board, seen, Set.of(issueId));
                            final ReadingCycle.Counted counted;
                            try {
                                counted =
                                        ReadingCycle.choose(
                                                previous.rounds(),
                                                round,
                                                choice,
                                                comment,
                                                previous.findings(),
                                                previous.unreadable(),
                                                reworks(board, work, run, issue));
                            } catch (final ReadingCycle.Refused refused) {
                                if ("ReadingRoundChanged".equals(refused.getMessage())) {
                                    throw WorkRefusal.readingRoundChanged(
                                            issueId, previous.rounds().rounds());
                                }
                                if ("ReadingNotStopped".equals(refused.getMessage())) {
                                    throw WorkRefusal.readingNotStopped(issueId);
                                }
                                if ("ReworkNeedsFindings".equals(refused.getMessage())) {
                                    throw WorkRefusal.reworkNeedsFindings(issueId);
                                }
                                throw WorkRefusal.invalidSettings();
                            }
                            final Offer reading =
                                    run.offers().stream()
                                            .filter(
                                                    o ->
                                                            ReportIntake.landedReader(o)
                                                                    && o.binding()
                                                                            .issues()
                                                                            .equals(
                                                                                    List.of(
                                                                                            issueId)))
                                            .reduce((left, right) -> right)
                                            .orElseThrow(
                                                    () -> WorkRefusal.readingNotStopped(issueId));
                            if (!NextStep.keeps(board, reading.binding())
                                    || !issue.state().equals(reading.binding().state())) {
                                throw WorkRefusal.readingNotStopped(issueId);
                            }
                            final NextStep.Settings settings =
                                    counted.next() == ReadingCycle.Next.REWORK
                                            ? reworkSettings(
                                                    board,
                                                    work,
                                                    reading.binding().rule(),
                                                    issue,
                                                    rework)
                                            : null;
                            final Draft draft = new Draft(run);
                            final List<String> following = new ArrayList<>();
                            Writes writes =
                                    follow(
                                            saves, board, work, draft, run, reading, issue, counted,
                                            choice, comment, settings, following);
                            writes = saves.reconcile(board, draft, writes, following);
                            final Set<String> targets = new java.util.TreeSet<>(writes.targets());
                            targets.add(issueId);
                            Edits.unchanged(board, seen, targets);
                            return new Chosen(
                                    saves.save(
                                            session,
                                            snapshot,
                                            draft,
                                            writes,
                                            reading.id(),
                                            board,
                                            issueId,
                                            seen),
                                    following);
                        });
        return saves.answer(saves.landed(chosen.planned()), chosen.following());
    }

    /** Of the story's runs, the one a choice is for; where none waits, the first that knows it. */
    private static @Nullable Run owning(
            final Snapshot snapshot, final Board board, final String story, final String issue) {
        final List<Run> runs = RunKeys.ofStory(snapshot, story);
        final @Nullable Run waiting = waiting(board, runs, issue);
        return waiting != null
                ? waiting
                : runs.stream()
                        .filter(run -> run.issues().containsKey(issue))
                        .findFirst()
                        .orElse(null);
    }

    /** What {@link WorkRun#readingWaits} says. */
    static @Nullable Run waiting(
            final Board board, final java.util.Collection<Run> runs, final String issue) {
        final @Nullable Issue at = board.issue(issue).orElse(null);
        return at == null || at.worker() == Worker.MANUAL
                ? null
                : runs.stream()
                        .filter(run -> waits(run, at))
                        .max(
                                java.util.Comparator.comparing(
                                        (Run run) -> java.time.Instant.parse(run.since())))
                        .orElse(null);
    }

    /** Whether the run's last reading of the issue stopped and the issue stands where it was. */
    private static boolean waits(final Run run, final Issue issue) {
        final NextStep.@Nullable Progress progress = run.issues().get(issue.id());
        return !run.stopped()
                && !run.halted()
                && progress != null
                && progress.rounds().stopped()
                && run.offers().stream()
                        .filter(
                                o ->
                                        ReportIntake.landedReader(o)
                                                && o.binding().issues().equals(List.of(issue.id())))
                        .reduce((left, right) -> right)
                        .filter(reading -> issue.state().equals(reading.binding().state()))
                        .isPresent();
    }

    /** Whether the rule of the issue's last reading takes it from its state to a rework. */
    private static boolean reworks(
            final Board board, final Work work, final Run run, final Issue issue) {
        final Map<String, WorkRule> rules = WorkRules.check(board.workflow(), work).rules();
        return run.offers().stream()
                .filter(ReportIntake::landedReader)
                .filter(o -> o.binding().issues().equals(List.of(issue.id())))
                .reduce((left, right) -> right)
                .map(o -> o.binding().rule().blocked())
                .map(rules::get)
                .filter(rule -> rule.from().contains(issue.state()))
                .isPresent();
    }

    /**
     * Takes a stopped reading where its choice leads: the stop is cleared and the next task
     * offered, kept for later while the issue waits for its children, or the issue moved on. A task
     * that cannot be offered leaves the stop, so the reading still waits for a choice.
     *
     * @return the writes of the issue moved on, or none
     */
    private static Writes follow(
            final RunSaves saves,
            final Board board,
            final Work work,
            final Draft draft,
            final Run run,
            final Offer reading,
            final Issue issue,
            final ReadingCycle.Counted counted,
            final ReadingCycle.Choice choice,
            final String comment,
            final NextStep.@Nullable Settings settings,
            final List<String> following) {
        final String story = run.story();
        final String issueId = issue.id();
        final NextStep.Progress previous = draft.progress(issueId);
        draft.progress.put(
                issueId,
                new NextStep.Progress(
                        counted.rounds(), previous.findings(), false, "NONE", previous.answer()));
        Writes writes = RunGuards.NOTHING;
        final String target =
                switch (counted.next()) {
                    case REVIEW -> reading.binding().rule().done();
                    case READ -> reading.binding().state();
                    case REWORK -> reading.binding().rule().blocked();
                    default -> null;
                };
        if (target == null) {
            draft.unavailable(
                    issueId,
                    draft.progress(issueId),
                    "the rule "
                            + reading.binding().state()
                            + " names no state for the choice "
                            + choice);
        } else {
            try {
                if (counted.next() == ReadingCycle.Next.REVIEW) {
                    if (NextStep.waitsForChildren(board, work, issue, target)) {
                        draft.set(
                                new Offer(
                                        reading.id(),
                                        reading.arguments(),
                                        reading.binding(),
                                        reading.status(),
                                        reading.task(),
                                        reading.containerId(),
                                        reading.machine(),
                                        reading.since(),
                                        reading.ended(),
                                        reading.fingerprint(),
                                        reading.following(),
                                        List.of(issueId),
                                        reading.refusal(),
                                        true,
                                        comment,
                                        null,
                                        null,
                                        reading.claim()));
                    } else {
                        writes = NextStep.writes(board, story, Map.of(issueId, target));
                    }
                } else if (counted.next() == ReadingCycle.Next.REWORK
                        && NextStep.waitsForChildren(board, work, issue, target)) {
                    draft.set(
                            new Offer(
                                    reading.id(),
                                    reading.arguments(),
                                    reading.binding(),
                                    reading.status(),
                                    reading.task(),
                                    reading.containerId(),
                                    reading.machine(),
                                    reading.since(),
                                    reading.ended(),
                                    reading.fingerprint(),
                                    reading.following(),
                                    List.of(issueId),
                                    reading.refusal(),
                                    false,
                                    comment,
                                    settings,
                                    null,
                                    reading.claim()));
                } else {
                    final WorkRule rule =
                            WorkRules.check(board.workflow(), work).rules().get(target);
                    if (rule == null
                            || counted.next() != ReadingCycle.Next.READ
                                    && !rule.from().contains(issue.state())) {
                        throw WorkRefusal.invalidSettings();
                    }
                    final Offer next =
                            saves.offer(
                                    NextStep.task(
                                            board,
                                            story,
                                            issue,
                                            target,
                                            rule,
                                            settings,
                                            run.comment(),
                                            NextStep.findingText(previous.findings())
                                                    + (comment.isEmpty() ? "" : "\n" + comment),
                                            RunSaves.lastBuild(run, issueId),
                                            PlanChat.of(run.plan(), null),
                                            run.plan() != null),
                                    story,
                                    run.plan());
                    draft.offers.add(next);
                    following.add(next.id());
                }
            } catch (final WorkRefusal | IllegalArgumentException cannotBuild) {
                // Nothing was offered, so the reading still waits for a choice.
                draft.unavailable(
                        issueId,
                        previous,
                        "the choice "
                                + choice
                                + " toward "
                                + target
                                + " cannot be offered: "
                                + NextStep.said(cannotBuild));
            }
        }
        return writes;
    }

    /**
     * Sends a reading of a running plan that just stopped for its blocking findings to the rework,
     * as the person's choice without words does. The stop stands where that choice would be
     * refused: a rule that names no state for a rework, an issue a person works, and one the run of
     * another story goes on with.
     *
     * @param snapshot the record as read
     * @param saves makes the new offer
     * @param board the board
     * @param work the project's work rules
     * @param draft the run with the reading's end taken
     * @param run the run before that end
     * @param reading the ended reading
     * @param following takes the id of the rework offered
     */
    static void rework(
            final RunSaves saves,
            final Snapshot snapshot,
            final Board board,
            final Work work,
            final Draft draft,
            final Run run,
            final Offer reading,
            final List<String> following) {
        if (reading.binding().rule().blocked() != null) {
            byItself(
                    saves,
                    snapshot,
                    board,
                    work,
                    draft,
                    run,
                    reading,
                    ReadingCycle.Choice.REWORK,
                    following);
        }
    }

    /**
     * Reads the issue of a reading of a running plan once more whose findings could not be read, as
     * the person's choice does. The stop stands where that choice would be refused.
     *
     * @param snapshot the record as read
     * @param saves makes the new offer
     * @param board the board
     * @param work the project's work rules
     * @param draft the run with the reading's end taken
     * @param run the run before that end
     * @param reading the ended reading
     * @param following takes the id of the reading offered
     */
    static void again(
            final RunSaves saves,
            final Snapshot snapshot,
            final Board board,
            final Work work,
            final Draft draft,
            final Run run,
            final Offer reading,
            final List<String> following) {
        byItself(
                saves,
                snapshot,
                board,
                work,
                draft,
                run,
                reading,
                ReadingCycle.Choice.ONE_MORE_ROUND,
                following);
    }

    /** Takes a stopped reading where a choice without words leads, made by the plan itself. */
    private static void byItself(
            final RunSaves saves,
            final Snapshot snapshot,
            final Board board,
            final Work work,
            final Draft draft,
            final Run run,
            final Offer reading,
            final ReadingCycle.Choice choice,
            final List<String> following) {
        final String id = reading.binding().issues().getFirst();
        final Issue issue = board.issue(id).orElseThrow();
        if (issue.worker() == Worker.MANUAL
                || RunGuards.elsewhere(snapshot, RunKeys.of(run), id).isPresent()) {
            return;
        }
        final NextStep.Progress stopped = draft.progress(id);
        final ReadingCycle.Counted counted =
                ReadingCycle.choose(
                        stopped.rounds(),
                        stopped.rounds().rounds(),
                        choice,
                        "",
                        stopped.findings(),
                        stopped.unreadable(),
                        true);
        follow(
                saves, board, work, draft, run, reading, issue, counted, choice, "", null,
                following);
    }

    /**
     * A reading choice planned under the record's lock, its save written outside it.
     *
     * @param planned the save
     * @param following the offers that follow
     */
    private record Chosen(RunSaves.Planned planned, List<String> following) {}

    /**
     * Checks a rework's settings against the Reworking rule for the issue's risk before anything is
     * saved; without that rule the rework cannot be built, so only no choice passes on to say so as
     * attention. No choice stays none, so the rework takes what the rule names for the risk.
     */
    private static NextStep.@Nullable Settings reworkSettings(
            final Board board,
            final Work work,
            final WorkRule reading,
            final Issue issue,
            final NextStep.@Nullable Settings chosen) {
        final String blocked = reading.blocked();
        final WorkRule rule =
                blocked == null
                        ? null
                        : WorkRules.check(board.workflow(), work).rules().get(blocked);
        if (blocked == null || rule == null) {
            if (chosen != null) {
                throw WorkRefusal.invalidSettings();
            }
            return null;
        }
        if (chosen == null) {
            return null;
        }
        return NextStep.Settings.of(
                rule, Choice.of(blocked, rule, board, List.of(issue)), chosen, false);
    }
}
