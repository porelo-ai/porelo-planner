package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.planner.core.work.Answer;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.PassOver;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;

/** What the tests of the run and of its parts share: the fixture, the record and the store. */
abstract class WorkRunSupport {

    /** A wait on an issue outside the board, done or not. */
    static org.fuin.porelo.planner.store.Wait waitOn(final boolean done) {
        return new org.fuin.porelo.planner.store.Wait("other-org/elsewhere#7", done, null);
    }

    /** The story ST1 with two free issues AA1 and AA2 of one repository, waiting on nothing. */
    static Fixture twoFree() {
        final Fixture f = heldBack();
        f.store.current =
                changed(
                        f.store.current,
                        "AA2",
                        i ->
                                new Issue(
                                        i.id(),
                                        i.repository(),
                                        i.title(),
                                        i.state(),
                                        i.size(),
                                        List.of(),
                                        i.parent(),
                                        i.link(),
                                        i.text()));
        return f;
    }

    /** The fixture's board with BB1, an agent's issue of another repository, in the story too. */
    static Board withSecondIssue(final Board board, final String state) {
        final Story story = board.stories().getFirst();
        return new Board(
                board.revision(),
                board.workflow(),
                List.of(
                        new Story(
                                story.id(),
                                story.title(),
                                story.state(),
                                story.priority(),
                                null,
                                List.of("AA1", "BB1"),
                                story.description(),
                                story.link())),
                java.util.stream.Stream.concat(
                                board.issues().stream(),
                                java.util.stream.Stream.of(
                                        new Issue(
                                                "BB1", "beta", "Other", state, null, List.of(),
                                                null, null, "")))
                        .toList(),
                org.fuin.porelo.planner.store.ProjectRepository.named(
                        List.of("project", "alpha", "beta")),
                List.of(),
                board.tracked());
    }

    /** A story's issues on a board, without one. */
    static List<String> without(final Board board, final String issue) {
        return board.story("ST1").orElseThrow().issues().stream()
                .filter(id -> !id.equals(issue))
                .toList();
    }

    /** The board with a story's issue list replaced. */
    static Board withIssues(final Board board, final String story, final List<String> issues) {
        final List<Story> stories = new java.util.ArrayList<>();
        for (final Story known : board.stories()) {
            stories.add(
                    known.id().equals(story)
                            ? new Story(
                                    known.id(),
                                    known.title(),
                                    known.state(),
                                    known.priority(),
                                    known.size(),
                                    issues,
                                    known.description(),
                                    known.link(),
                                    known.issuesWhole())
                            : known);
        }
        return new Board(
                board.revision(),
                board.workflow(),
                stories,
                board.issues(),
                board.repositories(),
                board.faults(),
                board.tracked());
    }

    /** The board with one more issue, made elsewhere, that no reading choice touches. */
    static Board withIssueMadeElsewhere(final Board board) {
        final List<Issue> issues = new java.util.ArrayList<>(board.issues());
        issues.add(
                new Issue(
                        "ZZ9",
                        board.issues().getFirst().repository(),
                        "Made elsewhere",
                        "Backlog",
                        "S",
                        List.of(),
                        null,
                        null,
                        "Made by another client."));
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                issues,
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** Builds AA1 and lets its reader end with a block that cannot be read. */
    static Answer unreadableReading(final Fixture f) {
        return readingEnded(f, "Findings:\n1. blocking | a.txt | x | not a line");
    }

    /** Builds AA1 and lets its reader end with the given answer. */
    static Answer readingEnded(final Fixture f, final String answer) {
        final var reader = readerStarted(f);
        return f.run.report(
                "reader",
                new Report(reader.offer(), Event.ENDED, "box", "workstation", ended(answer)));
    }

    /** Builds AA1 and starts its reader. */
    static Offered readerStarted(final Fixture f) {
        final var build =
                f.run.order(
                                "ST1",
                                "Building",
                                new WorkOrder.Decision(
                                        "AGENT", Basis.of(f.store.board()), null, "", 2, null))
                        .tasks()
                        .getFirst();
        f.start(build);
        final var reader =
                f.run.report(
                                "task",
                                new Report(
                                        build.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        ended("Built")))
                        .tasks()
                        .getFirst();
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        return reader;
    }

    static Report refused(final String offer, final String name, final String detail) {
        return Report.refused(
                offer,
                "workstation",
                new StartRefusal(name, Map.of("forge", "github.com"), detail));
    }

    /** The board with every story's issues taken away, as a move by hand leaves it. */
    static Board withoutStoryIssues(final Board board) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories().stream()
                        .map(
                                s ->
                                        new Story(
                                                s.id(),
                                                s.title(),
                                                s.state(),
                                                s.priority(),
                                                null,
                                                List.of(),
                                                s.description(),
                                                s.link()))
                        .toList(),
                board.issues(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** The offer of the given id in a run. */
    static Offer offerOf(final Run run, final String id) {
        return run.offers().stream().filter(o -> o.id().equals(id)).findFirst().orElseThrow();
    }

    /** The rules whose one for Reading names a reviewer at the work's place. */
    static Work reviewed(final Work work) {
        return reviewed(work, Roles.REVIEWER);
    }

    /** The rules whose one for Reading offers the role given, which reads another task's work. */
    static Work reviewed(final Work work, final Role role) {
        final WorkRule reading = work.rules().get("Reading");
        return NextStepTest.withRule(
                work,
                "Reading",
                new WorkRule(
                        reading.from(),
                        reading.done(),
                        reading.then(),
                        reading.blocked(),
                        reading.per(),
                        reading.modes(),
                        "Review {tasks} for {issues}.",
                        reading.models(),
                        reading.risks(),
                        null,
                        role));
    }

    static java.util.stream.Stream<Role> aProjectsOwnRoles() {
        return java.util.stream.Stream.of(Roles.TESTER, Roles.SCREENER);
    }

    /**
     * A complete answer at the head given, or at none, with the decision, points and held items
     * given.
     */
    static ReviewOpen at(
            final @Nullable String head,
            final ReviewOpen.Decision decision,
            final int points,
            final int held) {
        final ReviewOpen same = answer(decision, points, 0, held);
        return new ReviewOpen(
                head,
                decision,
                null,
                null,
                same.decisionSince(),
                same.points(),
                0,
                held,
                true,
                null,
                head + "-" + same.version());
    }

    /** The fixture's work waiting at the gate under a reviewer rule, its reviewer offered. */
    static Offer reviewerOffered(final Fixture f) {
        f.store.work = reviewed(f.store.work);
        waiting(f);
        assertThat(
                        f.run.placeRead(
                                "ST1", "AA1", atTask(at(COMMIT, ReviewOpen.Decision.OPEN, 0, 0))))
                .as("a new head at the kept push offers its reviewer")
                .isEqualTo(WorkRun.PlaceOutcome.READING_OFFERED);
        return f.run.work("ST1").offers().getLast();
    }

    static void endReviewer(final Fixture f, final Offer reviewer) {
        f.run.report(
                "reviewer", new Report(reviewer.id(), Event.STARTED, "rbox", "workstation", null));
        f.run.report(
                "reviewer",
                new Report(
                        reviewer.id(), Event.ENDED, "rbox", "workstation", unlanded("Reviewed")));
    }

    /** The fixture's work reviewed at the kept push, its reviewer ended there at {@code COMMIT}. */
    static Fixture reviewedAtThePlace() {
        final Fixture f = new Fixture();
        endReviewer(f, reviewerOffered(f));
        return f;
    }

    /** Whether the offer given is served at work in the run, judged on the fixture's board. */
    static boolean atWork(final Fixture f, final Run run, final String offer) {
        return WorkRun.atWork(
                run,
                run.offers().stream().filter(o -> o.id().equals(offer)).findFirst().orElseThrow(),
                f.store.board());
    }

    /** Gives the fixture a building rule that names no reading, as the walk's project. */
    static void noReading(final Fixture f) {
        final WorkRule building = f.store.work.rules().get("Building");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                building.from(),
                                "Review",
                                null,
                                building.blocked(),
                                building.per(),
                                building.modes(),
                                building.order(),
                                building.models(),
                                Roles.forRule(building.blocked(), null)));
    }

    /**
     * Drops the fixture's building rule, so that once its build waits under a building rule that
     * names no reading, neither the state it waits in nor the rule that built it can rework it.
     */
    static void noRework(final Fixture f) {
        final Map<String, WorkRule> rules = new java.util.LinkedHashMap<>(f.store.work.rules());
        rules.remove("Building");
        f.store.work = new Work(rules, f.store.work.faults());
    }

    /** The gate push of task, forwarded, and the answer at its own pull request, if one is open. */
    static PlaceRead forwarded(final String task, final @Nullable ReviewOpen own) {
        return new PlaceRead.Forwarded(
                RunPlace.gate(null, task),
                task,
                new ReviewOpen(
                        COMMIT,
                        ReviewOpen.Decision.APPROVED,
                        "f".repeat(40),
                        "porelo/" + task,
                        Instant.parse("2026-01-01T00:00:00Z"),
                        List.of(),
                        0,
                        0,
                        true,
                        null,
                        "forwarded"),
                own);
    }

    /** A read at the kept push of task, for task. */
    static PlaceRead atTask(final ReviewOpen answer) {
        return new PlaceRead.Opened(RunPlace.gate(null, "task"), "task", answer);
    }

    /** A complete answer with the decision, points, findings and held items given. */
    static ReviewOpen answer(
            final ReviewOpen.Decision decision,
            final int points,
            final int findings,
            final int held) {
        final Instant since = Instant.parse("2026-01-01T00:00:00Z");
        return new ReviewOpen(
                COMMIT,
                decision,
                null,
                null,
                since,
                java.util.stream.IntStream.range(0, points)
                        .mapToObj(
                                i ->
                                        new ReviewOpen.Point(
                                                "t" + i, null, null, "owner", since.plusSeconds(i)))
                        .toList(),
                findings,
                held,
                true,
                null,
                decision + "-" + points + "-" + findings + "-" + held);
    }

    /** An incomplete answer with Porelo's reason. */
    static ReviewOpen incomplete(final String reason, final ReviewOpen.Decision decision) {
        return new ReviewOpen(
                COMMIT, decision, null, null, null, List.of(), 0, 0, false, reason, "x-" + reason);
    }

    /** The run with the issues' progress given. */
    static Run withIssues(final Run run, final Map<String, NextStep.Progress> issues) {
        return new Run(
                run.id(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                issues,
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers());
    }

    /** An offer of the same binding not started yet, with the arguments given. */
    static Offer offeredLike(final Offer like, final WorkOrder.Task arguments) {
        return new Offer(
                java.util.UUID.randomUUID().toString(),
                arguments,
                like.binding(),
                "OFFERED",
                null,
                null,
                null,
                null,
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    /** The run with the offers given. */
    static Run withOffers(final Run run, final List<Offer> offers) {
        return new Run(
                run.id(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                offers,
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers());
    }

    /** The fixture's board with a second issue AA2 of story ST1, in AA1's repository and state. */
    static Board withSiblingIssue(final Board board) {
        final Issue first = board.issue("AA1").orElseThrow();
        final Story story = board.stories().getFirst();
        return new Board(
                board.revision(),
                board.workflow(),
                List.of(
                        new Story(
                                story.id(),
                                story.title(),
                                story.state(),
                                story.priority(),
                                null,
                                List.of("AA1", "AA2"),
                                story.description(),
                                story.link())),
                List.of(
                        first,
                        new Issue(
                                "AA2",
                                first.repository(),
                                "Other",
                                first.state(),
                                null,
                                List.of(),
                                null,
                                null,
                                "")),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    static Offered waiting(final Fixture f) {
        final Offered build = f.order().tasks().getFirst();
        f.start(build);
        f.run.report(
                "task",
                new Report(build.offer(), Event.ENDED, "box", "workstation", unlanded("Built")));
        return build;
    }

    /**
     * A complete answer returning the push with the given count of open points, one item held back
     * from the run, so the read keeps the answer and sends no author back.
     */
    static ReviewOpen opened(final String version, final int points) {
        final Instant since = Instant.parse("2026-01-01T00:00:00Z");
        return new ReviewOpen(
                COMMIT,
                ReviewOpen.Decision.RETURNED,
                null,
                null,
                since,
                java.util.stream.IntStream.range(0, points)
                        .mapToObj(
                                i ->
                                        new ReviewOpen.Point(
                                                "t" + i, null, null, "owner", since.plusSeconds(i)))
                        .toList(),
                0,
                1,
                true,
                null,
                version);
    }

    /** Porelo's record of a run of AA1 in the container, role, repository and place given. */
    static TaskRecord record(
            final String container,
            final Role.@Nullable Workspace role,
            final @Nullable String repository,
            final @Nullable RunPlace place) {
        return new TaskRecord(
                container,
                container,
                "project",
                repository,
                List.of("AA1"),
                Instant.parse("2026-01-01T00:00:00Z"),
                null,
                null,
                List.of(),
                role,
                place,
                0);
    }

    /**
     * Puts a void author run of AA1 first among its run's offers, as a run that replaced an older
     * one carries it: task earlier in container box-0, its work waiting at the gate. Keeps that
     * push as AA1's place, with the answer given read there.
     */
    static IssuePlace earlierPlace(final Fixture f, final @Nullable ReviewOpen answer) {
        final Run run = f.run.work("ST1");
        final Offer like =
                run.offers().stream()
                        .filter(o -> o.binding().issues().contains("AA1") && !o.binding().reading())
                        .findFirst()
                        .orElseThrow();
        final Offer earlier =
                new Offer(
                        java.util.UUID.randomUUID().toString(),
                        like.arguments(),
                        like.binding(),
                        "VOID",
                        "earlier",
                        "box-0",
                        "workstation",
                        "2026-01-01T00:00:00Z",
                        unlanded("Built"),
                        "earlier",
                        List.of(),
                        List.of(),
                        null,
                        false,
                        "",
                        null);
        final List<Offer> offers = new java.util.ArrayList<>();
        offers.add(earlier);
        offers.addAll(run.offers());
        final IssuePlace place =
                answer == null
                        ? IssuePlace.atGate("earlier", earlier.id())
                        : IssuePlace.atGate("earlier", earlier.id()).read(answer);
        f.record.value =
                withPlace(
                        withRun(
                                f.record.value,
                                new Run(
                                        run.id(),
                                        run.story(),
                                        run.to(),
                                        run.mode(),
                                        run.comment(),
                                        run.coordinator(),
                                        run.readingRounds(),
                                        run.issueReadingRounds(),
                                        run.repositories(),
                                        run.since(),
                                        offers,
                                        run.issues(),
                                        run.stopped(),
                                        run.halted(),
                                        run.pending(),
                                        run.places())),
                        "AA1",
                        place);
        return place;
    }

    /** The record with the story's run keeping the place given for the issue. */
    static Snapshot withPlace(final Snapshot record, final String issue, final IssuePlace place) {
        final Run run = record.runs().get("ST1");
        final Map<String, IssuePlace> places = new java.util.LinkedHashMap<>(run.places());
        places.put(issue, place);
        return withRun(
                record,
                new Run(
                        run.id(),
                        run.story(),
                        run.to(),
                        run.mode(),
                        run.comment(),
                        run.coordinator(),
                        run.readingRounds(),
                        run.issueReadingRounds(),
                        run.repositories(),
                        run.since(),
                        run.offers(),
                        run.issues(),
                        run.stopped(),
                        run.halted(),
                        run.pending(),
                        places,
                        run.placeOffers()));
    }

    /** The record as one written before ends carried where their work landed reads. */
    static Snapshot withoutLandings(final Snapshot snapshot) {
        final Map<String, Run> runs = new java.util.LinkedHashMap<>();
        snapshot.runs()
                .forEach(
                        (story, run) ->
                                runs.put(
                                        story,
                                        new Run(
                                                run.id(),
                                                run.story(),
                                                run.to(),
                                                run.mode(),
                                                run.comment(),
                                                run.coordinator(),
                                                run.readingRounds(),
                                                run.issueReadingRounds(),
                                                run.repositories(),
                                                run.since(),
                                                run.offers().stream()
                                                        .map(WorkRunTest::withoutLanding)
                                                        .toList(),
                                                run.issues(),
                                                run.stopped(),
                                                run.halted(),
                                                run.pending())));
        return new Snapshot(snapshot.generation(), runs);
    }

    /** The record as one written before offers named the tasks a reader reads. */
    static Snapshot withoutReads(final Snapshot snapshot) {
        final Map<String, Run> runs = new java.util.LinkedHashMap<>();
        snapshot.runs()
                .forEach(
                        (story, run) ->
                                runs.put(
                                        story,
                                        new Run(
                                                run.id(),
                                                run.story(),
                                                run.to(),
                                                run.mode(),
                                                run.comment(),
                                                run.coordinator(),
                                                run.readingRounds(),
                                                run.issueReadingRounds(),
                                                run.repositories(),
                                                run.since(),
                                                run.offers().stream()
                                                        .map(WorkRunTest::withoutReads)
                                                        .toList(),
                                                run.issues(),
                                                run.stopped(),
                                                run.halted(),
                                                run.pending())));
        return new Snapshot(snapshot.generation(), runs);
    }

    static Offer withoutReads(final Offer o) {
        final WorkOrder.Task a = o.arguments();
        return new Offer(
                o.id(),
                new WorkOrder.Task(
                        a.repository(),
                        a.issues(),
                        a.role(),
                        a.agent(),
                        a.model(),
                        a.effort(),
                        a.mode(),
                        a.prompt()),
                o.binding(),
                o.status(),
                o.task(),
                o.containerId(),
                o.machine(),
                o.since(),
                o.ended(),
                o.fingerprint(),
                o.following(),
                o.deferred(),
                o.refusal(),
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework());
    }

    static Offer withoutLanding(final Offer o) {
        final Ended end = o.ended();
        return new Offer(
                o.id(),
                o.arguments(),
                o.binding(),
                o.status(),
                o.task(),
                o.containerId(),
                o.machine(),
                o.since(),
                end == null
                        ? null
                        : new Ended(
                                end.at(), end.finished(), end.why(), end.answer(), end.unpushed()),
                o.fingerprint(),
                o.following(),
                o.deferred(),
                o.refusal(),
                o.reviewAnyway(),
                o.reworkComment(),
                o.rework());
    }

    /** One issue whose first of two readings stopped on a blocking finding. */
    static Fixture stoppedOnFirstOfTwo() {
        final Fixture f = new Fixture();
        f.store.work =
                NextStepTest.withRule(f.store.work, "Reworking", NextStepTest.choices("Reading"));
        final var build =
                f.run.order(
                                "ST1",
                                "Building",
                                new WorkOrder.Decision(
                                        "AGENT", Basis.of(f.store.board()), null, "", 2, null))
                        .tasks()
                        .getFirst();
        f.start(build);
        final var reader =
                f.run.report(
                                "task",
                                new Report(
                                        build.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        ended("Built")))
                        .tasks()
                        .getFirst();
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "reader",
                new Report(
                        reader.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        ended("Findings:\n1. blocking | - | - | Preserve data")));
        return f;
    }

    /** The board with one issue standing in another state, as a store read gives it. */
    static Board inState(final Board board, final String id, final String state) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        !i.id().equals(id)
                                                ? i
                                                : new Issue(
                                                        i.id(),
                                                        i.repository(),
                                                        i.title(),
                                                        state,
                                                        i.size(),
                                                        i.blockedBy(),
                                                        i.parent(),
                                                        i.link(),
                                                        i.text(),
                                                        i.worker(),
                                                        i.risk()))
                        .toList(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /**
     * One issue whose first of two readings stopped on a blocking finding, under rules where the
     * reading takes work only from the build and the rework's then leads back to the reading.
     */
    static Fixture reworkingThenReading() {
        final Fixture f = new Fixture();
        Board board = f.store.board();
        board = board;
        board = board;
        f.store.current = board;
        final var build =
                f.run.order(
                                "ST1",
                                "Building",
                                new WorkOrder.Decision(
                                        "AGENT", Basis.of(f.store.board()), null, "", 2, null))
                        .tasks()
                        .getFirst();
        f.offered.add(build.task());
        f.start(build);
        final var reader =
                f.run.report(
                                "task",
                                new Report(
                                        build.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        ended("Built")))
                        .tasks()
                        .getFirst();
        f.offered.add(reader.task());
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "reader",
                new Report(
                        reader.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        ended("Findings:\n1. blocking | - | - | Preserve data")));
        final NextStep.Progress stopped =
                java.util.Objects.requireNonNull(f.run.work("ST1").issues().get("AA1"));
        assertThat(List.of(stopped.reason(), stopped.rounds().rounds()))
                .as("the reading stopped on its blocking finding, one round of two counted")
                .containsExactly("BLOCKING_FINDINGS", 1);
        return f;
    }

    /** A rule in the fixture's mode and model, with the given from, then, blocked and per. */
    static WorkRule rule(
            final List<String> from,
            final @Nullable String then,
            final @Nullable String blocked,
            final WorkRule.Per per) {
        return new WorkRule(
                from,
                "Review",
                then,
                blocked,
                per,
                List.of("AGENT"),
                "Work {story}: {issues}; {tasks}",
                Map.of("codex", "model"),
                Roles.forRule(blocked, null));
    }

    static Writes writes(final String issue, final String state) {
        return new Writes(Map.of(issue, state), Map.of());
    }

    /** The store's refusals that come before it writes anything. */
    static List<StoreException> refusedBeforeWriting() {
        return List.of(
                new StoreException.Changed(List.of("AA1")),
                new StoreException.BasisIncomplete(List.of("AA1")),
                new StoreException.StaleRevision("board@2"),
                new StoreException.NotSavable("AA1", "failed"),
                new StoreException.NoForgeAccess("https://github.com", "Projects"),
                new StoreException.Busy("alpha"));
    }

    /** A task's end the store refused before writing, kept under Needs you; its group's id. */
    static String keptEnd(final Fixture f, final Offered offer) {
        f.start(offer);
        f.store.failure = new StoreException.NotSavable("AA1", "failed");
        assertThatThrownBy(() -> endReport(f, offer))
                .as("the end's save is refused before writing")
                .isInstanceOf(StoreException.NotSavable.class);
        f.store.failure = null;
        return java.util.Objects.requireNonNull(endOf(f, offer).refusal()).group();
    }

    static Answer endReport(final Fixture f, final Offered offer) {
        return f.run.report(
                "task",
                new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built")));
    }

    static Offer endOf(final Fixture f, final Offered offer) {
        return f.run.work("ST1").offers().stream()
                .filter(o -> o.id().equals(offer.offer()))
                .findFirst()
                .orElseThrow();
    }

    /** Starts the offer's task on a thread of its own, its group held at the queue. */
    static CompletableFuture<Void> heldStart(
            final Fixture f, final Offered offer, final CountDownLatch[] held)
            throws InterruptedException {
        final CompletableFuture<Void> starting = CompletableFuture.runAsync(() -> f.start(offer));
        assertThat(held[0].await(5, TimeUnit.SECONDS))
                .as("the start's group at the store")
                .isTrue();
        return starting;
    }

    /** The record with an offer's stage result set pending under a save, or taken away. */
    static Snapshot withResult(
            final Snapshot record,
            final String offer,
            final HandedResults.@Nullable Handed result) {
        final Map<String, HandedResults.Handed> results =
                new java.util.LinkedHashMap<>(record.results());
        if (result == null) {
            results.remove(offer);
        } else {
            results.put(offer, result);
        }
        return new Snapshot(record.generation() + 1, record.runs(), results);
    }

    static HandedResults.Handed pendingResult(final String issue, final String save) {
        return new HandedResults.Handed(
                HandedResults.PENDING, "task", List.of(issue), List.of(), "", 1, save);
    }

    /** The record with one run put in, as another call wrote it. */
    static Snapshot withRun(final Snapshot record, final Run run) {
        final Map<String, Run> runs = new java.util.LinkedHashMap<>(record.runs());
        // The same run given another plan stands under its new key alone.
        runs.values().removeIf(stood -> stood.id().equals(run.id()));
        runs.put(org.fuin.porelo.planner.core.work.RunKeys.of(run), run);
        return new Snapshot(record.generation() + 1, runs, record.results())
                .withMoves(record.moves());
    }

    /** A run of another story with a started task on every issue the run's offers name. */
    static Run atWorkUnder(final Run run, final String story) {
        return new Run(
                "other-" + run.id(),
                run.plan(),
                story,
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers().stream().map(o -> RunSaves.withStatus(o, "STARTED")).toList(),
                run.issues(),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }

    /** The run with a save's mark set. */
    static Run marked(final Run run, final @Nullable PendingSave mark) {
        // The run keeps the plan it belongs to, so a plan's test sees its own run marked.
        return new Run(
                run.id(),
                run.plan(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                run.issues(),
                run.stopped(),
                run.halted(),
                mark,
                Map.of(),
                List.of(),
                List.of());
    }

    /** A run of another story, offering nothing, with the given mark. */
    static Run otherStory(final Run like, final String story, final @Nullable PendingSave mark) {
        return new Run(
                java.util.UUID.randomUUID().toString(),
                story,
                like.to(),
                like.mode(),
                like.comment(),
                like.coordinator(),
                like.readingRounds(),
                like.issueReadingRounds(),
                like.repositories(),
                like.since(),
                List.of(),
                Map.of(),
                false,
                false,
                mark);
    }

    /** A build's end that finished and pushed everything, declaring {@code declared}. */
    static Report blocked(final Offered build, final WorkEnds.@Nullable Declared declared) {
        return new Report(
                build.offer(),
                Event.ENDED,
                "box",
                "workstation",
                new Ended(
                        "2026-01-01T00:00:00Z",
                        true,
                        "A key is missing",
                        "Built",
                        0,
                        List.of(),
                        declared));
    }

    /** A reading started by hand of the issue in Review, ended with blocking findings. */
    static Fixture blockedHandReading() {
        final Fixture f = readInReview();
        final var offer = f.handReading().tasks().getFirst();
        f.run.report("again", new Report(offer.offer(), Event.STARTED, "box", "workstation", null));
        final var blocked =
                f.run.report(
                        "again",
                        new Report(
                                offer.offer(),
                                Event.ENDED,
                                "box",
                                "workstation",
                                ended("Findings:\n1. blocking | - | - | Preserve data")));
        assertThat(blocked.work().issues().get("AA1").rounds().stopped())
                .as("the hand reading stopped for the person")
                .isTrue();
        return f;
    }

    /** A story whose issue was built where it landed, read clean once and now stands in Review. */
    static Fixture readInReview() {
        final Fixture f = new Fixture();
        final var build = f.order().tasks().getFirst();
        f.start(build);
        final var reader =
                f.run.report(
                                "task",
                                new Report(
                                        build.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        ended("Built")))
                        .tasks()
                        .getFirst();
        f.run.report(
                "reader", new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
        f.run.report(
                "reader",
                new Report(
                        reader.offer(), Event.ENDED, "box", "workstation", ended("Findings:\n")));
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the first reading reached Review")
                .isEqualTo("Review");
        f.store.work = handReadable(f.store.work);
        return f;
    }

    /** The rules whose one for Reading also reads from Review. */
    static Work handReadable(final Work work) {
        final WorkRule reading = work.rules().get("Reading");
        return NextStepTest.withRule(
                work,
                "Reading",
                new WorkRule(
                        List.of("Building", "Reworking", "Review"),
                        reading.done(),
                        reading.then(),
                        reading.blocked(),
                        reading.per(),
                        reading.modes(),
                        reading.order(),
                        reading.models(),
                        Roles.forRule(reading.blocked(), null)));
    }

    /** The mark of a save in flight, by an id of its own. */
    static PendingSave pendingMark() {
        return new PendingSave(java.util.UUID.randomUUID().toString(), List.of("AA1"));
    }

    /** An end whose work already landed, as Porelo reports it once its work left the gate. */
    static Ended ended(final String answer) {
        return new Ended(
                "2026-01-01T00:00:00Z", true, "", answer, 0, List.of(landing("work/built")));
    }

    /** An end whose work still waits at the gate. */
    static Ended unlanded(final String answer) {
        return new Ended("2026-01-01T00:00:00Z", true, "", answer, 0, List.of());
    }

    static Report landed(final Offered offer, final String branch) {
        return new Report(
                offer.offer(), Event.LANDED, "box", "workstation", null, List.of(landing(branch)));
    }

    /** A commit as Porelo names it on a task's row. */
    static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

    /** Where Porelo reports a task's work landed on {@code branch}. */
    static NextStep.Landing landing(final String branch) {
        return new NextStep.Landing(
                branch, "refs/landed/task/" + branch, "origin/landed/task/" + branch, COMMIT);
    }

    /** The order's words for the task's work landed on {@code branch}. */
    static String readsWork(final String branch) {
        return "the work of Porelo task task: commit "
                + COMMIT
                + " on origin/landed/task/"
                + branch
                + ", after `git fetch origin`";
    }

    /** A Start from AA1's raised row: it names the issue and passes over its reason. */
    static Order again(final Fixture f, final PassOver passOver) {
        return naming(f, passOver, List.of("AA1"));
    }

    /** A Start naming {@code issues}, passing over {@code passOver}, or nothing when null. */
    static Order naming(
            final Fixture f, final @Nullable PassOver passOver, final List<String> issues) {
        return f.run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT", Basis.of(f.store.board()), null, "", 1, null, issues, null),
                new Start(null, passOver));
    }

    /** Builds AA1 and lets its builder run out of time, leaving {@code unpushed} commits. */
    static Run failedBuild(final Fixture f, final int unpushed) {
        final var build = f.order().tasks().getFirst();
        f.start(build);
        final Run failed =
                f.run.report(
                                "task",
                                new Report(
                                        build.offer(),
                                        Event.ENDED,
                                        "box",
                                        "workstation",
                                        new Ended(
                                                "2026-01-01T00:00:00Z",
                                                false,
                                                "Out of time",
                                                "",
                                                unpushed)))
                        .work();
        assertThat(failed.issues().get("AA1").reason())
                .as("the failed task raised the issue")
                .isEqualTo("FAILED");
        return failed;
    }

    /** The run with other issues' progress and offers. */
    static Run withIssues(
            final Run run, final Map<String, NextStep.Progress> issues, final List<Offer> offers) {
        return new Run(
                run.id(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                offers,
                issues,
                run.stopped(),
                run.halted(),
                run.pending());
    }

    /** Warns ST1 for its missing priority, with the Priority correction offered. */
    static void withPriorityCorrection(final Fixture f) {
        final Board before = f.store.board();
        f.store.current =
                new Board(
                        before.revision(),
                        before.workflow(),
                        before.stories().stream()
                                .map(
                                        story ->
                                                story.id().equals("ST1")
                                                        ? story.withWarnings(
                                                                List.of(
                                                                        Warning.noPriority()
                                                                                .offering(
                                                                                        new org.fuin
                                                                                                .porelo
                                                                                                .planner
                                                                                                .store
                                                                                                .Correction(
                                                                                                "Priority",
                                                                                                Story
                                                                                                        .PRIORITIES))))
                                                        : story)
                                .toList(),
                        before.issues(),
                        before.repositories(),
                        List.of(),
                        before.tracked());
    }

    /** ST1 gains AA2, which its started task was not given, and ST2 without a run holds AA3. */
    static void withSecondIssueAndOtherStory(final Fixture f) {
        final Board before = f.store.board();
        f.store.current =
                new Board(
                        before.revision(),
                        before.workflow(),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Building",
                                        "High",
                                        null,
                                        List.of("AA1", "AA2"),
                                        "",
                                        null),
                                new Story(
                                        "ST2",
                                        "Other",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA3"),
                                        "",
                                        null)),
                        List.of(
                                before.issue("AA1").orElseThrow(),
                                new Issue(
                                        "AA2", "alpha", "Second", "Backlog", null, List.of(), null,
                                        null, ""),
                                new Issue(
                                        "AA3", "alpha", "Other", "Backlog", null, List.of(), null,
                                        null, "")),
                        before.repositories(),
                        List.of(),
                        before.tracked());
    }

    static Offered role(final List<Offered> tasks, final String role) {
        return tasks.stream()
                .filter(o -> Roles.duty(o.task()).equals(role))
                .findFirst()
                .orElseThrow();
    }

    static void endMain(final Fixture f, final Offered main) {
        f.run.report(
                "task",
                new Report(main.offer(), Event.ENDED, "box", "workstation", ended("Built")));
    }

    static void startChild(final Fixture f, final Offered child) {
        f.run.report("child", new Report(child.offer(), Event.STARTED, "box", "workstation", null));
    }

    /**
     * Moves as the window does: the preview first, then the save with its digest; the save ends and
     * the runs look at it, as they do after every save.
     */
    static <T> T moved(
            final Fixture f,
            final List<Moves.Move> moves,
            final java.util.function.Supplier<T> save) {
        final MovePreview preview = f.run.itemSaves().batches().preview(moves, LaidBoard.NONE);
        final Board before = f.store.current;
        final T saved = saved(f, moves, preview, save);
        f.queue.saves.moved(before, f.store.current);
        f.run.savesEnded();
        return saved;
    }

    /** Saves the moves a preview showed, as the window does. */
    static <T> T saved(
            final Fixture f,
            final List<Moves.Move> moves,
            final MovePreview preview,
            final java.util.function.Supplier<T> save) {
        return f.run.itemSaves()
                .batches()
                .moves(
                        moves,
                        preview.basis(),
                        preview.digest("https://example.org/own.git", null),
                        "https://example.org/own.git",
                        null,
                        LaidBoard.NONE,
                        board -> {
                            throw new AssertionError("a move that changes nothing");
                        },
                        save);
    }

    /** Checks the fixture's saves by items, as GitHub's store does, with these issues added. */
    static void itemsChecked(final Fixture f, final Issue... added) {
        final Board held = f.store.current;
        final List<Issue> issues = new java.util.ArrayList<>(held.issues());
        issues.addAll(List.of(added));
        final Board board =
                new Board(
                        held.revision(),
                        held.workflow(),
                        held.stories(),
                        issues,
                        held.repositories(),
                        List.of(),
                        held.tracked());
        f.store.current = board;
        f.store.github = board;
        f.store.itemsChecked = true;
    }

    /** The board with one issue's title or parent changed, as an edit on the tracker. */
    static Board edited(
            final Board board, final String id, final String title, final @Nullable String parent) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        !i.id().equals(id)
                                                ? i
                                                : new Issue(
                                                        i.id(),
                                                        i.repository(),
                                                        title,
                                                        i.state(),
                                                        i.size(),
                                                        i.blockedBy(),
                                                        parent,
                                                        i.link(),
                                                        i.text(),
                                                        i.worker(),
                                                        i.risk()))
                        .toList(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** The board with an issue closed on the tracker. */
    static Board closedOn(final Board board, final String id) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream()
                        .map(
                                i ->
                                        !i.id().equals(id)
                                                ? i
                                                : new Issue(
                                                        i.id(),
                                                        i.repository(),
                                                        i.title(),
                                                        "Finished",
                                                        i.size(),
                                                        i.blockedBy(),
                                                        i.parent(),
                                                        i.link(),
                                                        i.text(),
                                                        i.worker(),
                                                        i.risk()))
                        .toList(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** An issue outside the story, in its first state. */
    static Issue apart(final String id, final @Nullable String parent) {
        return new Issue(id, "alpha", "Apart", "Backlog", null, List.of(), parent, null, "");
    }

    /** Ends a task, built or read without findings. */
    static List<Offered> ran(final Fixture f, final Offered offer, final String answer) {
        final String task = "task-" + offer.offer();
        f.run.report(task, new Report(offer.offer(), Event.STARTED, "box", "workstation", null));
        return f.run.report(
                        task,
                        new Report(offer.offer(), Event.ENDED, "box", "workstation", ended(answer)))
                .tasks();
    }

    /** The reader offered for one issue. */
    static Offered readerOf(final List<Offered> readers, final String id) {
        return readers.stream()
                .filter(o -> o.task().issues().equals(List.of(id)))
                .findFirst()
                .orElseThrow();
    }

    /** Starts the story's work again as its raised row does: its issue, past the reason shown. */
    static Order rowStart(final Fixture f) {
        final Run run = java.util.Objects.requireNonNull(f.run.work("ST1"));
        final String reason = run.issues().get("AA1").reason();
        return f.run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        Basis.of(f.store.board()),
                        null,
                        "",
                        1,
                        null,
                        List.of("AA1"),
                        null),
                new Start(null, f.passOver(run, "AA1", reason)));
    }

    static String conflictOf(final Throwable refused) {
        return ((WorkRefusal) refused).name();
    }

    /** The board with story ST1 reading the state given. */
    static Board storyIn(final Board board, final String state) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories().stream()
                        .map(
                                s ->
                                        new Story(
                                                s.id(),
                                                s.title(),
                                                state,
                                                s.priority(),
                                                s.size(),
                                                s.issues(),
                                                s.description(),
                                                s.link()))
                        .toList(),
                board.issues(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** The board with the story's own Status written on the tracker, which its version holds. */
    static Board statusWritten(final Board board, final String state) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories().stream()
                        .map(
                                s ->
                                        new Story(
                                                s.id(),
                                                s.title(),
                                                state,
                                                true,
                                                s.priority(),
                                                s.size(),
                                                s.issues(),
                                                s.description(),
                                                s.link(),
                                                s.issuesWhole(),
                                                s.closedAt(),
                                                s.warnings()))
                        .toList(),
                board.issues(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** The board with no measured state, so its workflow tells no backlog state. */
    static Board unmeasured(final Board board) {
        return new Board(
                board.revision(),
                new Workflow(
                                board.workflow().states(),
                                board.workflow().phases(),
                                board.workflow().closed(),
                                List.of())
                        .marked(board.workflow().working(), board.workflow().review()),
                board.stories(),
                board.issues(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** An issue of alpha in Backlog that the given issue blocks. */
    static Issue blocked(final String id, final String by) {
        return new Issue(
                id,
                "alpha",
                "Held",
                "Backlog",
                null,
                List.of(by),
                null,
                null,
                "**What must be true.** Held.");
    }

    /** The board with an issue added to story ST1. */
    static Board withIssue(final Board board, final Issue issue) {
        final List<Issue> issues = new java.util.ArrayList<>(board.issues());
        issues.add(issue);
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories().stream()
                        .map(
                                s -> {
                                    final List<String> ids = new java.util.ArrayList<>(s.issues());
                                    ids.add(issue.id());
                                    return new Story(
                                            s.id(),
                                            s.title(),
                                            s.state(),
                                            s.priority(),
                                            s.size(),
                                            ids,
                                            s.description(),
                                            s.link());
                                })
                        .toList(),
                issues,
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** The board with story ST1 warned about in a way that holds its work. */
    static Board warnedStory(final Board board) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories().stream()
                        .map(
                                s ->
                                        new Story(
                                                s.id(),
                                                s.title(),
                                                s.state(),
                                                s.priority(),
                                                s.size(),
                                                s.issues(),
                                                s.description(),
                                                s.link(),
                                                s.issuesWhole(),
                                                s.closedAt(),
                                                List.of(Warning.parentOutsideProject()),
                                                s.version(),
                                                s.labels()))
                        .toList(),
                board.issues(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** The run with a save's mark set, keeping what it holds back. */
    static Run pending(final Run run, final PendingSave mark) {
        return new Run(
                run.id(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                run.issues(),
                run.stopped(),
                run.halted(),
                mark,
                run.places(),
                run.placeOffers(),
                run.heldBack());
    }

    /** ST1 with AA1 and AA2 in Backlog, AA2 blocked by AA1, its review state Review. */
    static Fixture heldBack() {
        final Fixture f = new Fixture();
        final Board source = f.store.current;
        f.store.current =
                new Board(
                        source.revision(),
                        new Workflow(
                                        source.workflow().states(),
                                        List.of(),
                                        source.workflow().closed(),
                                        List.of("Building", "Reading", "Review"))
                                .marked(source.workflow().working(), source.workflow().review()),
                        List.of(
                                new Story(
                                        "ST1",
                                        "Story",
                                        "Backlog",
                                        "High",
                                        null,
                                        List.of("AA1", "AA2"),
                                        "",
                                        null)),
                        List.of(
                                new Issue(
                                        "AA1",
                                        "alpha",
                                        "First",
                                        "Backlog",
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        "**What must be true.** First."),
                                new Issue(
                                        "AA2",
                                        "alpha",
                                        "Second",
                                        "Backlog",
                                        null,
                                        List.of("AA1"),
                                        null,
                                        null,
                                        "**What must be true.** Second.")),
                        source.repositories(),
                        List.of(),
                        source.tracked());
        return f;
    }

    /** The board with one issue in another state. */
    static Board moved(final Board board, final String id, final String state) {
        return changed(
                board,
                id,
                i ->
                        new Issue(
                                i.id(),
                                i.repository(),
                                i.title(),
                                state,
                                i.size(),
                                i.blockedBy(),
                                i.parent(),
                                i.link(),
                                i.text(),
                                i.worker(),
                                i.risk(),
                                i.estimate(),
                                i.minutes(),
                                i.priority(),
                                i.warnings(),
                                i.waitsOn()));
    }

    /** The board with one issue changed. */
    static Board changed(
            final Board board,
            final String id,
            final java.util.function.UnaryOperator<Issue> change) {
        return new Board(
                board.revision(),
                board.workflow(),
                board.stories(),
                board.issues().stream().map(i -> i.id().equals(id) ? change.apply(i) : i).toList(),
                board.repositories(),
                List.of(),
                board.tracked());
    }

    /** The board with an issue in another repository. */
    static Board inRepository(final Board board, final String id, final String repository) {
        final Board wider =
                new Board(
                        board.revision(),
                        board.workflow(),
                        board.stories(),
                        board.issues(),
                        org.fuin.porelo.planner.store.ProjectRepository.named(
                                List.of("alpha", repository)),
                        List.of(),
                        board.tracked());
        return changed(
                wider,
                id,
                issue ->
                        new Issue(
                                issue.id(),
                                repository,
                                issue.title(),
                                issue.state(),
                                issue.size(),
                                List.of(),
                                issue.parent(),
                                null,
                                issue.text()));
    }

    /** The run stopped or halted as given. */
    static Run copied(final Run run, final boolean stopped, final boolean halted) {
        return new Run(
                run.id(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                run.issues(),
                stopped,
                halted,
                run.pending(),
                run.places(),
                run.placeOffers(),
                run.heldBack());
    }

    /** The run as another story's into a reading, holding nothing back nor freeing anything. */
    static Run copied(final Run run, final String story) {
        return new Run(
                run.id(),
                story,
                "Reading",
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                run.issues(),
                false,
                false,
                null,
                run.places(),
                run.placeOffers(),
                List.of());
    }

    static final class Memory implements WorkRun.Record {
        volatile Snapshot value = new Snapshot(0, Map.of());

        /**
         * What a reader is answered while a save's mark stands, as the durable record answers the
         * runs as they were last settled; null for the record as it stands.
         */
        volatile @Nullable Snapshot shown;

        boolean refuseReaders;
        boolean held;
        int writes;

        /** How often the writer lock was taken. */
        int locks;

        /** Runs once when the lock is next taken, as another call's change right before it. */
        @Nullable Runnable onLock;

        /** Thrown once as the lock is let go after a step that marked a save. */
        @Nullable RuntimeException refuseEnd;

        @Nullable Board checkedBoard;

        /** Whether a write reused or lowered a generation already written. */
        boolean wentBack;

        /** Guards the short steps, which never wait for the writer's monitor. */
        private final Object steps = new Object();

        /** The ids of the marks standing. */
        final java.util.Set<String> marks = new java.util.HashSet<>();

        /** Runs once in the next outcome step, before its change, as a step that waits. */
        volatile @Nullable Runnable onOutcome;

        /** Refuses each next outcome step's write, as a record that cannot be written. */
        volatile @Nullable Throwable refuseOutcome;

        /** Refuses the next outcome step's write once. */
        volatile @Nullable RuntimeException refuseOutcomeOnce;

        /** Publishes the last complete generation without entering the writer's monitor. */
        @Override
        public Snapshot latest() {
            final Snapshot settled = shown;
            return settled != null ? settled : value;
        }

        @Override
        public Snapshot standing() {
            return value;
        }

        @Override
        public WorkRun.Mark mark(
                final String id, final java.util.function.UnaryOperator<Snapshot> change) {
            synchronized (steps) {
                if (!marks.add(id)) {
                    throw new IllegalArgumentException("A mark with this id is in flight");
                }
                try {
                    next(change);
                } catch (final RuntimeException refused) {
                    marks.remove(id);
                    throw refused;
                }
                return () -> id;
            }
        }

        @Override
        public Snapshot outcome(
                final WorkRun.Mark mark, final java.util.function.UnaryOperator<Snapshot> change) {
            final Runnable hook = onOutcome;
            if (hook != null) {
                onOutcome = null;
                hook.run();
            }
            synchronized (steps) {
                if (!marks.contains(mark.id())) {
                    return value;
                }
                final Throwable refused = refuseOutcome;
                if (refused instanceof Error error) {
                    throw error;
                }
                if (refused != null) {
                    throw (RuntimeException) refused;
                }
                final RuntimeException once = refuseOutcomeOnce;
                if (once != null) {
                    refuseOutcomeOnce = null;
                    throw once;
                }
                next(change);
                marks.remove(mark.id());
                steps.notifyAll();
                return value;
            }
        }

        @Override
        public void abandon(final WorkRun.Mark mark) {
            synchronized (steps) {
                marks.remove(mark.id());
                steps.notifyAll();
            }
        }

        /** Counted down by each caller that begins to wait for a mark. */
        volatile CountDownLatch awaiting = new CountDownLatch(1);

        /** Waits at most two seconds. */
        @Override
        public boolean awaitEnded(final String id) {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            synchronized (steps) {
                awaiting.countDown();
                while (marks.contains(id)) {
                    final long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        return false;
                    }
                    try {
                        TimeUnit.NANOSECONDS.timedWait(steps, left);
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return true;
            }
        }

        /** Keeps the events in the record, as this record has no plan's log. */
        @Override
        public synchronized void commitPlanLines(
                final String id,
                final java.util.function.LongFunction<List<String>> lines,
                final java.util.function.UnaryOperator<Snapshot> change) {
            final Map<String, List<org.fuin.porelo.planner.store.PlanStore.Line>> events =
                    new java.util.LinkedHashMap<>(value.planEvents());
            final List<org.fuin.porelo.planner.store.PlanStore.Line> its =
                    new java.util.ArrayList<>(events.getOrDefault(id, List.of()));
            final long first = its.size() + 1;
            final List<String> made = lines.apply(first);
            for (int at = 0; at < made.size(); at++) {
                its.add(new org.fuin.porelo.planner.store.PlanStore.Line(first + at, made.get(at)));
            }
            events.put(id, its);
            synchronized (steps) {
                next(now -> change.apply(now).withPlanEvents(events));
            }
        }

        /** Writes the next generation of the record as it stands, changed; under the steps. */
        private void next(final java.util.function.UnaryOperator<Snapshot> change) {
            final Snapshot now = value;
            final Snapshot changed = change.apply(now);
            final Snapshot next = changed.withGeneration(now.generation() + 1);
            capacity(next);
            writes++;
            value = next;
        }

        /** Shown each record about to be written. */
        volatile java.util.function.Consumer<Snapshot> onWrite = snapshot -> {};

        /** Fakes only capacity, not the store. */
        void capacity(final Snapshot snapshot) {
            onWrite.accept(snapshot);
            if (refuseReaders
                    && snapshot.runs().values().stream()
                            .flatMap(r -> r.offers().stream())
                            .anyMatch(o -> o.status().equals("OFFERED") && o.binding().reading())) {
                throw WorkRefusal.recordUnavailable("project", "The work record is full.");
            }
        }

        /** Whether another call holds the writer lock, so a try for it is declined. */
        volatile boolean busy;

        /** Refuses the next write of a whole generation, as a record that cannot be written. */
        volatile @Nullable RuntimeException refuseWrite;

        @Override
        public <T extends @Nullable Object> boolean tryLocked(final WorkRun.Action<T> action) {
            if (busy) {
                return false;
            }
            locked(action);
            return true;
        }

        /** Serializes actions as a disk record must. */
        @Override
        public synchronized <T extends @Nullable Object> T locked(final WorkRun.Action<T> action) {
            locks++;
            final Runnable hook = onLock;
            if (hook != null) {
                onLock = null;
                hook.run();
            }
            held = true;
            try {
                final T answered = apply(action);
                final RuntimeException refused = refuseEnd;
                if (refused != null && !marks.isEmpty()) {
                    refuseEnd = null;
                    throw refused;
                }
                return answered;
            } finally {
                held = false;
            }
        }

        private <T extends @Nullable Object> T apply(final WorkRun.Action<T> action) {
            return action.apply(
                    new WorkRun.Session() {
                        /** Preserves state between service instances. */
                        @Override
                        public Snapshot read() {
                            return value;
                        }

                        /** Replaces one complete generation. */
                        @Override
                        public void write(final Snapshot snapshot) {
                            final RuntimeException refused = refuseWrite;
                            if (refused != null) {
                                refuseWrite = null;
                                throw refused;
                            }
                            writes++;
                            wentBack |= snapshot.generation() <= value.generation();
                            value = snapshot;
                        }

                        /** Fakes only capacity, not the store. */
                        @Override
                        public void preflight(final Snapshot snapshot) {
                            capacity(snapshot);
                        }

                        /** Keeps the board a decision's save is checked against. */
                        @Override
                        public void preflightIssue(
                                final Snapshot snapshot, final Board board, final String issue) {
                            checkedBoard = board;
                            preflight(snapshot);
                        }
                    });
        }
    }

    static final class Fixture {
        final FakeStore store = new FakeStore();
        final Memory record = new Memory();
        final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        final HeldQueue queue = new HeldQueue(store);
        final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        final WorkRun run = new WorkRun(store, store.rules, record, clock, told::add, queue);

        /** The orders a fixture offered on its way, as the window was given them. */
        final List<WorkOrder.Task> offered = new java.util.ArrayList<>();

        Order order() {
            return order(Start.NONE);
        }

        Order order(final Start start) {
            return order(start, Basis.of(store.board()));
        }

        Order order(final Start start, final Basis seen) {
            return run.order(
                    "ST1",
                    "Building",
                    new WorkOrder.Decision("AGENT", seen, null, "", 1, null),
                    start);
        }

        /** The story's run halted by a refused save of its task's start, the task since ended. */
        Run halted() {
            final Offered offer = order().tasks().getFirst();
            store.failure = new StoreException.Unreachable("alpha", "timed out");
            assertThatThrownBy(() -> start(offer))
                    .as("the start's save is refused")
                    .isInstanceOf(StoreException.Unreachable.class);
            store.failure = null;
            run.report(
                    "task",
                    new Report(offer.offer(), Event.ENDED, "box", "workstation", ended("Built")));
            final Run halted = java.util.Objects.requireNonNull(run.work("ST1"));
            assertThat(halted.halted()).as("the refused save halts the run").isTrue();
            assertThat(active("ST1")).as("no task of the halted run is at work").isEmpty();
            return halted;
        }

        List<String> active(final String story) {
            return run.active(story);
        }

        PassOver passOver(final Run of, final String issue, final String reason) {
            return new PassOver(issue, reason, of.id());
        }

        Order handReading() {
            return run.order(
                    "ST1",
                    "Reading",
                    new WorkOrder.Decision(
                            "AGENT",
                            Basis.of(store.board()),
                            null,
                            "",
                            null,
                            null,
                            List.of("AA1"),
                            null));
        }

        /**
         * Orders the story's issue and its sub-issue in a task each, as where only the sub-issue
         * was built before, since its rework goes to the task that built it.
         */
        Order orderApart() {
            record.value =
                    record.value.withBuilds(
                            Map.of(
                                    "AA1.1",
                                    new IssueBuild(
                                            "00000000-0000-4000-8000-000000000001",
                                            "earlier",
                                            "alpha",
                                            List.of(),
                                            null,
                                            false)));
            return order();
        }

        void start(final Offered offer) {
            run.report(
                    "task", new Report(offer.offer(), Event.STARTED, "box", "workstation", null));
        }

        List<Offered> readers() {
            final var tasks = orderApart().tasks();
            final var main =
                    tasks.stream()
                            .filter(o -> Roles.duty(o.task()).equals("MAIN"))
                            .findFirst()
                            .orElseThrow();
            final var child =
                    tasks.stream()
                            .filter(o -> Roles.duty(o.task()).equals("BUILDER"))
                            .findFirst()
                            .orElseThrow();
            start(main);
            run.report(
                    "child", new Report(child.offer(), Event.STARTED, "box", "workstation", null));
            run.report(
                    "task",
                    new Report(main.offer(), Event.ENDED, "box", "workstation", ended("Built")));
            final var readers =
                    run.report(
                                    "child",
                                    new Report(
                                            child.offer(),
                                            Event.ENDED,
                                            "box",
                                            "workstation",
                                            ended("Built")))
                            .tasks();
            for (final Offered reader : readers) {
                run.report(
                        "reader-" + reader.task().issues().getFirst(),
                        new Report(reader.offer(), Event.STARTED, "box", "workstation", null));
            }
            return readers;
        }
    }

    static final class FakeStore implements PlanningStore {
        /** The board keeps the field Plan, which a released plan marks its issues in. */
        @Override
        public boolean keepsPlanMarks() {
            return true;
        }

        Board current;

        /** The project's work rules as they stand. */
        Work work = NextStepTest.rules();

        /** The holder of the project's work rules. */
        final ProjectRules rules = () -> work;

        int saves;

        /**
         * Writes a plan's mark in the field Plan of each issue of a story on the board held, as the
         * release of the plan's draft does before the plan runs.
         *
         * @param story the story
         * @param mark the mark, this planner's host id and the plan's id
         */
        void mark(final String story, final String mark) {
            final List<String> marked = current.story(story).map(Story::issues).orElseThrow();
            current =
                    new Board(
                            current.revision(),
                            current.workflow(),
                            current.stories(),
                            current.issues().stream()
                                    .map(i -> marked.contains(i.id()) ? i.withPlan(mark) : i)
                                    .toList(),
                            current.repositories(),
                            List.of(),
                            current.tracked());
        }

        @Nullable StoreException failure;

        /** What reading the board throws, or null for the board. */
        @Nullable StoreException unreadable;

        /** What the tracker answers now of the issues' waits, or null for the board's. */
        java.util.@Nullable Map<String, List<org.fuin.porelo.planner.store.Wait>> waitsNow;

        /** What asking the tracker of the issues' waits throws, or null for an answer. */
        @Nullable StoreException waitsFailure;

        /** Runs before the tracker answers of the waits, with the issues asked for. */
        java.util.function.Consumer<java.util.Collection<String>> onWaits = issues -> {};

        @Override
        public java.util.Map<String, List<org.fuin.porelo.planner.store.Wait>> waitsNow(
                final java.util.Collection<String> issues) {
            onWaits.accept(issues);
            final var failed = waitsFailure;
            if (failed != null) {
                throw failed;
            }
            final var now = waitsNow;
            return now != null ? now : PlanningStore.super.waitsNow(issues);
        }

        /** Commits another writer makes right before each next save, as a moving repository. */
        final java.util.ArrayDeque<java.util.function.UnaryOperator<Board>> moves =
                new java.util.ArrayDeque<>();

        int moved;

        FakeStore() {
            final Board source = NextStepTest.board("Backlog", "Finished");
            current =
                    new Board(
                            source.revision(),
                            source.workflow(),
                            source.stories(),
                            List.of(source.issues().getFirst()),
                            source.repositories(),
                            List.of(),
                            source.tracked());
        }

        /** The board reads asked for. */
        int boardReads;

        /** Whether the store holds no board yet, as a tracker's store after a start. */
        boolean holdsNone;

        @Override
        public boolean reloadsAlone() {
            return true;
        }

        /** What each read of the board does first, as a store that looks at its files then. */
        Runnable looks = () -> {};

        /** Whether the failure set refuses the next save alone. */
        boolean failsOnce;

        /** Returns exactly the saved planning state, read whole once the board was dropped. */
        @Override
        public Board board() {
            boardReads++;
            final StoreException out = unreadable;
            if (out != null) {
                throw out;
            }
            looks.run();
            if (dropped) {
                dropped = false;
                return refresh();
            }
            return current;
        }

        /**
         * Whether saves by versions are checked as GitHub's store checks them: against the items
         * read afresh from {@link #github}, which the queued moves change, the board held showing
         * only what a refused save names read anew.
         */
        boolean itemsChecked;

        /** The board as the tracker holds it, in the mode that checks items. */
        @Nullable Board github;

        /** The saves by versions asked for, refused or not. */
        int attempts;

        /** Whether a refused save fails to read its items again, so the store drops its board. */
        boolean dropsBoard;

        /** Whether the board is dropped, so the next answer reads it whole. */
        boolean dropped;

        /** Run each time the store is asked whether it holds a board. */
        volatile @Nullable Runnable onHeld;

        @Override
        public java.util.Optional<Revision> held() {
            final Runnable hook = onHeld;
            if (hook != null) {
                hook.run();
            }
            return dropped || holdsNone
                    ? java.util.Optional.empty()
                    : java.util.Optional.of(current.revision());
        }

        /** The whole reads asked for. */
        int refreshes;

        /**
         * What a whole read finds besides the board held, as the tracker holds it, or throws; none
         * where the board held is the tracker's.
         */
        java.util.function.@Nullable UnaryOperator<Board> onRefresh;

        /** Models refresh without another system. */
        @Override
        public Board refresh() {
            refreshes++;
            final java.util.function.UnaryOperator<Board> found = onRefresh;
            if (found != null) {
                current = found.apply(current);
            }
            final Board truth = github;
            if (itemsChecked && truth != null) {
                current = truth;
            }
            return current;
        }

        /** Checks items as GitHub's store does in the mode that checks items, else as any store. */
        @Override
        public Board save(final Basis basis, final Writes writes, final Recheck recheck) {
            attempts++;
            final StoreException refusal = failure;
            if (refusal != null) {
                if (failsOnce) {
                    failure = null;
                }
                throw refusal;
            }
            final Board truth = github;
            if (!itemsChecked || truth == null) {
                return PlanningStore.super.save(basis, writes, recheck);
            }
            Board now = truth;
            final java.util.function.UnaryOperator<Board> move = moves.poll();
            if (move != null) {
                moved++;
                now = move.apply(now);
                github = now;
            }
            // One read before the write: the targets, the items the rule names and their
            // sub-issues, as the tracker holds them, folded onto the board held.
            final java.util.Set<String> read = new java.util.TreeSet<>(writes.targets());
            read.addAll(recheck.from());
            now.issues().stream()
                    .filter(i -> i.parent() != null && recheck.from().contains(i.parent()))
                    .forEach(i -> read.add(i.id()));
            final Board fresh = folded(current, now, read);
            try {
                basis.unchanged(fresh, writes.targets());
                recheck.rule().accept(org.fuin.porelo.planner.store.Dependencies.of(fresh));
            } catch (final StoreException.Changed changed) {
                // The store reads the items named again, and only those.
                if (dropsBoard) {
                    dropped = true;
                } else {
                    current = folded(current, now, java.util.Set.copyOf(changed.ids()));
                }
                throw changed;
            }
            current = now;
            final Board saved = written(writes);
            github = saved;
            return saved;
        }

        /** The board held with the items named as the tracker holds them. */
        static Board folded(final Board held, final Board truth, final java.util.Set<String> ids) {
            final List<Issue> issues = new java.util.ArrayList<>();
            for (final Issue issue : held.issues()) {
                if (!ids.contains(issue.id())) {
                    issues.add(issue);
                } else {
                    truth.issue(issue.id()).ifPresent(issues::add);
                }
            }
            truth.issues().stream()
                    .filter(i -> ids.contains(i.id()) && held.issue(i.id()).isEmpty())
                    .forEach(issues::add);
            final List<Story> stories = new java.util.ArrayList<>();
            for (final Story story : held.stories()) {
                if (!ids.contains(story.id())) {
                    stories.add(story);
                } else {
                    truth.story(story.id()).ifPresent(stories::add);
                }
            }
            return new Board(
                    new Revision(held.revision().value() + "+"),
                    held.workflow(),
                    stories,
                    issues,
                    held.repositories(),
                    List.of(),
                    held.tracked());
        }

        /** Runs at the start of each save, as a GitHub call that takes its time. */
        @Nullable Runnable onSave;

        /** Makes store writes observable and can refuse before changing them. */
        @Override
        public Board save(final Revision revision, final Writes writes) {
            final Runnable hook = onSave;
            if (hook != null) {
                hook.run();
            }
            if (failure != null) {
                throw failure;
            }
            final java.util.function.UnaryOperator<Board> move = moves.poll();
            if (move != null) {
                moved++;
                final Board other = move.apply(current);
                current =
                        new Board(
                                new Revision("moved@" + moved),
                                other.workflow(),
                                other.stories(),
                                other.issues(),
                                other.repositories(),
                                List.of(),
                                other.tracked());
            }
            if (!revision.equals(current.revision())) {
                throw new StoreException.StaleRevision(current.revision().value());
            }
            return written(writes);
        }

        /**
         * When the next move written entered its state, as a tracker tells it, each later move a
         * minute after; null for a store that tells none.
         */
        java.time.@Nullable Instant stamps;

        /** Writes onto the board held, as the store's read after its writes shows them. */
        private Board written(final Writes writes) {
            saves++;
            final List<Issue> issues =
                    current.issues().stream()
                            .map(
                                    i -> {
                                        final String state =
                                                writes.issues().getOrDefault(i.id(), i.state());
                                        final Issue written =
                                                new Issue(
                                                                i.id(),
                                                                i.repository(),
                                                                i.title(),
                                                                state,
                                                                i.size(),
                                                                i.blockedBy(),
                                                                i.parent(),
                                                                i.link(),
                                                                i.text(),
                                                                i.worker(),
                                                                i.risk(),
                                                                i.estimate(),
                                                                i.minutes())
                                                        // The field Plan stays, or takes the
                                                        // text written; an empty one frees it.
                                                        .withPlan(planOf(writes, i))
                                                        .withNames(i.names());
                                        final java.time.Instant stamp = stamps;
                                        if (stamp == null) {
                                            return written;
                                        }
                                        if (state.equals(i.state())) {
                                            return written.withStateSince(i.stateSince());
                                        }
                                        stamps = stamp.plusSeconds(60);
                                        return written.withStateSince(stamp);
                                    })
                            .toList();
            final List<Story> stories =
                    current.stories().stream()
                            .map(
                                    s ->
                                            new Story(
                                                    s.id(),
                                                    s.title(),
                                                    writes.stories()
                                                            .getOrDefault(
                                                                    s.id(),
                                                                    storyState(
                                                                            s.issues().stream()
                                                                                    .map(
                                                                                            id ->
                                                                                                    issues
                                                                                                            .stream()
                                                                                                            .filter(
                                                                                                                    i ->
                                                                                                                            id
                                                                                                                                    .equals(
                                                                                                                                            i
                                                                                                                                                    .id()))
                                                                                                            .findFirst()
                                                                                                            .orElseThrow()
                                                                                                            .state())
                                                                                    .toList())),
                                                    s.priority(),
                                                    null,
                                                    s.issues(),
                                                    s.description(),
                                                    s.link()))
                            .toList();
            current =
                    new Board(
                            new Revision("board@" + (saves + 1)),
                            current.workflow(),
                            stories,
                            issues,
                            current.repositories(),
                            List.of(),
                            current.tracked());
            return current;
        }

        /** An issue's field Plan after the writes: the text written, else the field it holds. */
        private static @Nullable String planOf(final Writes writes, final Issue issue) {
            final @Nullable String text = writes.plans().get(issue.id());
            if (text == null) {
                return issue.plan();
            }
            return text.isEmpty() ? null : text;
        }

        /** The stage results saved. */
        final List<org.fuin.porelo.planner.store.StageResult> results = new java.util.ArrayList<>();

        /** The issue whose blockers the next write of them refuses, once. */
        @Nullable String refusesBlockersOf;

        /** Saves a stage's result by moving its issues to the states it names. */
        /** Blocked-by lists written, by issue, in order. */
        final java.util.Map<String, List<String>> blockers = new java.util.LinkedHashMap<>();

        @Override
        public Board setBlockedBy(
                final Revision revision, final String issue, final List<String> blockedBy) {
            if (failure != null) {
                throw failure;
            }
            if (!revision.equals(current.revision())) {
                throw new StoreException.StaleRevision(current.revision().value());
            }
            if (issue.equals(refusesBlockersOf)) {
                refusesBlockersOf = null;
                throw new StoreException.NotSavable(issue, issue + ": refused");
            }
            blockers.put(issue, List.copyOf(blockedBy));
            current =
                    changed(
                            current,
                            issue,
                            i ->
                                    new Issue(
                                            i.id(),
                                            i.repository(),
                                            i.title(),
                                            i.state(),
                                            i.size(),
                                            blockedBy,
                                            i.parent(),
                                            i.link(),
                                            i.text(),
                                            i.worker(),
                                            i.risk(),
                                            i.estimate(),
                                            i.minutes(),
                                            i.priority(),
                                            i.warnings(),
                                            i.waitsOn(),
                                            i.version(),
                                            i.labels(),
                                            i.stateSince()));
            return current;
        }

        @Override
        public Board saveResult(
                final Revision revision,
                final org.fuin.porelo.planner.store.StageResult result,
                final org.fuin.porelo.planner.store.@org.jspecify.annotations.Nullable StageEntry
                        stage) {
            if (failure != null) {
                throw failure;
            }
            results.add(result);
            final Map<String, String> moved = new java.util.LinkedHashMap<>();
            result.issues().forEach(issue -> moved.put(issue.id(), issue.to()));
            final Board saved = written(new Writes(moved, Map.of()));
            if (itemsChecked) {
                github = saved;
            }
            return saved;
        }

        /** One issue's state is the aggregate in this fixture. */
        @Override
        public String storyState(final List<String> states) {
            return states.isEmpty() ? "Backlog" : states.getFirst();
        }
    }
}
