package org.fuin.porelo.planner.core.views;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.OpenWork;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.WorkProposal;
import org.fuin.porelo.planner.core.query.Answer;
import org.fuin.porelo.planner.core.query.Catalog;
import org.fuin.porelo.planner.core.query.Column;
import org.fuin.porelo.planner.core.query.Query;
import org.fuin.porelo.planner.core.query.QueryRefusal;
import org.fuin.porelo.planner.core.query.View;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Wait;
import org.fuin.porelo.planner.store.Worker;
import org.junit.jupiter.api.Test;

/** Each view says of the model what the model says of itself. */
class ModelViewsTest {

    private static final Caller ME = new Caller("me", true);

    private static Catalog catalog(final Caller caller, final Held held, final Records records) {
        return ModelViews.of(
                Fakes.board(),
                Fakes.snapshot(),
                caller,
                run -> run.id().equals(Fakes.RUN_ME) ? "me" : "you",
                held,
                records);
    }

    private static Catalog catalog() {
        return catalog(ME, task -> 2, List::of);
    }

    private static List<List<Object>> rows(final String text) {
        return List.copyOf(Query.answer(text, catalog()).rows());
    }

    private static Object cell(final String text) {
        return rows(text).getFirst().getFirst();
    }

    // A change of a column must fail a test, since an agent's saved question reads it by name.
    @Test
    void theTwelveViewsListTheirColumnsAndTypes() {
        final Answer views = Query.answer("SHOW VIEWS", catalog());

        assertThat(views.rows())
                .extracting(row -> row.get(0))
                .containsExactly(
                        "issues",
                        "stories",
                        "blockers",
                        "breaches",
                        "runs",
                        "runIssues",
                        "durations",
                        "openWork",
                        "offers",
                        "plan",
                        "placements",
                        "planEvents");
        final List<String> described = new ArrayList<>();
        for (final View view : catalog().views()) {
            view.columns().stream()
                    .map(Column::name)
                    .forEach(name -> described.add(view.name() + "." + name));
        }
        assertThat(described)
                .contains(
                        "issues.minutesLeft",
                        "issues.openBlocker",
                        "issues.behindStory",
                        "issues.atWork",
                        "stories.minutesLeft",
                        "blockers.open",
                        "breaches.rule",
                        "runs.held",
                        "runIssues.placeWaits",
                        "durations.p80",
                        "openWork.unestimated");
    }

    // A story named only through a parent must still show on the child, as the story rules reach
    // it.
    @Test
    void anIssueTakesItsStoryAndItsStoryStateThroughAParent() {
        assertThat(rows("SELECT id, story, storyState FROM issues WHERE id = 'own#3'"))
                .containsExactly(List.of("own#3", "own#100", "Implementing"));
        assertThat(rows("SELECT id FROM issues WHERE story IS NULL"))
                .extracting(row -> row.get(0))
                .containsExactly("own#4", "own#5");
    }

    @Test
    void minutesLeftAndTheFirstOpenBlockerAreTheModelsOwn() {
        final Board board = Fakes.board();
        final var left = OpenWork.minutesLeft(board);

        for (final var row : rows("SELECT id, minutesLeft, openBlocker FROM issues")) {
            final String id = (String) row.get(0);
            assertThat(row.get(1)).as("minutes left of " + id).isEqualTo(left.get(id));
            final var blockers = WorkProposal.openBlockers(board, board.issue(id).orElseThrow());
            assertThat(row.get(2))
                    .as("first open blocker of " + id)
                    .isEqualTo(blockers.isEmpty() ? null : blockers.getFirst());
        }
        assertThat(rows("SELECT id FROM issues WHERE openBlocker = 'own#2'"))
                .extracting(row -> row.get(0))
                .containsExactly("own#3");
    }

    // A blocker in review is done by the code's rule, so the issue behind it is free.
    @Test
    void aBlockerInReviewIsNotOpenAndOneTheBoardLacksIs() {
        assertThat(rows("SELECT issue, blocker, blockerState, outside, open FROM blockers"))
                .containsExactly(
                        List.of("own#3", "own#2", "Implementing", false, true),
                        List.of("own#5", "own#4", "Review", false, false));
    }

    // Issue own#1 stands in Backlog while its story is Implementing; the view must say so by id.
    @Test
    void behindStoryNamesTheIssuesTheStoryWarningWouldName() {
        assertThat(rows("SELECT id FROM issues WHERE behindStory = TRUE"))
                .extracting(row -> row.get(0))
                .containsExactly("own#1");
        assertThat(rows("SELECT rule, story, issues FROM breaches WHERE rule = 'IssueBehindStory'"))
                .containsExactly(List.of("IssueBehindStory", "own#100", List.of("own#1")));
        assertThat(rows("SELECT story, issues FROM breaches WHERE rule = 'IssueInNoStory'"))
                .containsExactly(java.util.Arrays.asList(null, List.of("own#4", "own#5")));
    }

    @Test
    void storiesAndOpenWorkCountWhatIsLeft() {
        assertThat(rows("SELECT id, issueCount, issuesWhole FROM stories"))
                .containsExactly(List.of("own#100", 3L, true));
        assertThat(rows("SELECT repository, state, issues, unestimated FROM openWork"))
                .contains(List.of("own", "Implementing", 1L, 0L));
    }

    // An issue a started task works must show as at work, so an agent does not start it twice.
    @Test
    void atWorkIsTrueForTheIssueAStartedOfferWorks() {
        assertThat(rows("SELECT id FROM issues WHERE atWork = TRUE"))
                .extracting(row -> row.get(0))
                .containsExactly("own#2");
    }

    // The records are Porelo's: without any, nothing is claimed; when Porelo is silent, say so.
    @Test
    void durationsAreEmptyWithoutRecordsAndUnavailableOnlyWhenReadAndUnanswered() {
        assertThat(Query.answer("SELECT size FROM durations", catalog()).rows()).isEmpty();
        final AtomicInteger read = new AtomicInteger();
        final Catalog silent =
                catalog(
                        ME,
                        task -> 0,
                        () -> {
                            read.incrementAndGet();
                            throw new TaskRecords.Unanswered("Porelo gave no answer");
                        });

        assertThat(Query.answer("SELECT id FROM issues", silent).rows()).hasSize(6);
        assertThat(read).hasValue(0);
        final QueryRefusal refusal =
                catchThrowableOfType(
                        QueryRefusal.class,
                        () -> Query.answer("SELECT size FROM durations", silent));
        assertThat(refusal.name()).isEqualTo("ViewUnavailable");
        assertThat(refusal.getMessage())
                .isEqualTo("The view durations cannot be built: Porelo gave no answer.");
        assertThat(refusal.parameters()).containsEntry("view", "durations");
    }

    private static Catalog catalogOf(final Board board, final Snapshot snapshot) {
        return ModelViews.of(board, snapshot, ME, run -> "me", task -> null, List::of);
    }

    private static Snapshot noRuns() {
        return new Snapshot(1, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    }

    // A sub-issue named directly by a later story is that story's, not its ancestor's story's.
    @Test
    void anIssueNamedDirectlyByALaterStoryBelongsToItNotToTheStoryOfItsAncestor() {
        final List<Issue> issues =
                List.of(
                        Fakes.issue("own#1", "Backlog", "S", null, null),
                        Fakes.issue("own#2", "Backlog", "S", "own#1", null),
                        Fakes.issue("own#3", "Backlog", "S", null, null),
                        Fakes.issue("own#4", "Backlog", "S", "own#3", null),
                        Fakes.issue("own#5", "Backlog", "S", "own#4", null));
        final Board board =
                Fakes.boardOf(
                        issues,
                        List.of(
                                Fakes.story("own#101", "own#1", "own#3"),
                                Fakes.story("own#102", "own#2", "own#4")));

        final var rows =
                Query.answer("SELECT id, story FROM issues ORDER BY id", catalogOf(board, noRuns()))
                        .rows();

        assertThat(rows)
                .containsExactly(
                        List.of("own#1", "own#101"),
                        List.of("own#2", "own#102"),
                        List.of("own#3", "own#101"),
                        List.of("own#4", "own#102"),
                        List.of("own#5", "own#102"));
    }

    // A blocker the board lacks holds the issue back, and an outside wait is a row of its own.
    @Test
    void aMissingBlockerAndAnOutsideWaitAreRowsAndOpenUntilDone() {
        final Issue waiting =
                new Issue(
                        "own#1",
                        "own",
                        "Waits",
                        "Backlog",
                        "S",
                        List.of("own#99"),
                        null,
                        null,
                        "",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        null,
                        null,
                        "High",
                        List.of(),
                        List.of(
                                new Wait("other-org/elsewhere#7", false, null),
                                new Wait("other-org/elsewhere#8", true, null)));
        final Board board = Fakes.boardOf(List.of(waiting), List.of());

        final var rows =
                Query.answer(
                                "SELECT issue, blocker, blockerState, outside, open FROM blockers",
                                catalogOf(board, noRuns()))
                        .rows();

        assertThat(rows)
                .containsExactly(
                        java.util.Arrays.asList("own#1", "own#99", null, false, true),
                        java.util.Arrays.asList("own#1", "other-org/elsewhere#7", null, true, true),
                        java.util.Arrays.asList(
                                "own#1", "other-org/elsewhere#8", null, true, false));
        assertThat(
                        Query.answer(
                                        "SELECT id, openBlocker FROM issues",
                                        catalogOf(board, noRuns()))
                                .rows())
                .containsExactly(List.of("own#1", "own#99"));
    }

    // The durations rows are the finished issues' samples, by repository and size order, then the
    // project's own row of each size; a size with fewer than five in the project has no figure.
    @Test
    void durationsListEachRepositoryAndSizeWithItsSamplesMedianAndEightiethPercentile() {
        final Instant t0 = Instant.parse("2026-11-10T08:00:00Z");
        final List<Issue> issues = new ArrayList<>();
        final List<TaskRecord> records = new ArrayList<>();
        final String[] sizes = {"S", "S", "S", "S", "S", "XS", "M"};
        for (int i = 0; i < sizes.length; i++) {
            final String id = "own#" + (i + 1);
            issues.add(Fakes.issue(id, "Finished", sizes[i], null, null));
            records.add(
                    new TaskRecord(
                            "t" + i,
                            "t" + i,
                            "example",
                            "own",
                            List.of(id),
                            t0,
                            t0.plusSeconds(60L * 10 * (i + 1)),
                            TaskRecord.End.DONE,
                            List.of()));
        }
        final Catalog catalog =
                ModelViews.of(
                        Fakes.boardOf(issues, List.of()),
                        noRuns(),
                        ME,
                        run -> "me",
                        task -> null,
                        () -> records);

        final var rows =
                Query.answer(
                                "SELECT repository, size, samples, projectSamples, median, p80,"
                                        + " source FROM durations",
                                catalog)
                        .rows();

        assertThat(rows)
                .containsExactly(
                        java.util.Arrays.asList("own", "XS", 1L, 1L, null, null, "none"),
                        java.util.Arrays.asList("own", "S", 5L, 5L, 30.0, 40.0, "repository"),
                        java.util.Arrays.asList("own", "M", 1L, 1L, null, null, "none"),
                        java.util.Arrays.asList(null, "XS", 1L, 1L, null, null, "none"),
                        java.util.Arrays.asList(null, "S", 5L, 5L, 30.0, 40.0, "project"),
                        java.util.Arrays.asList(null, "M", 1L, 1L, null, null, "none"));
    }

    // All three kept places show their kind, and the owner sees the place in words.
    @Test
    void runIssuesShowEachKindOfKeptPlaceAndWhatTheLastReadingSaid() {
        final String id = Fakes.RUN_ME;
        final Run base = Fakes.run(id, "mine", "2026-11-01T10:00:00Z");
        final var review =
                new IssuePlace.Review(
                        "a".repeat(40),
                        ReviewOpen.Decision.RETURNED,
                        null,
                        null,
                        Instant.parse("2026-11-01T12:00:00Z"),
                        List.of(),
                        0,
                        2,
                        1,
                        "v1");
        final Map<String, IssuePlace> places =
                Map.of(
                        "own#1",
                        new IssuePlace(
                                RunPlace.gate("own", "task-aaaa"),
                                false,
                                "task-aaaa",
                                List.of(id),
                                review),
                        "own#2",
                        new IssuePlace(
                                new RunPlace(null, "https://example.org/pr/1", null),
                                false,
                                "task-bbbb",
                                List.of(id),
                                null),
                        "own#3",
                        new IssuePlace(RunPlace.own(), false, "task-cccc", List.of(id), null));
        final Map<String, NextStep.Progress> progress =
                Map.of(
                        "own#1", NextStep.Progress.start(3),
                        "own#2", NextStep.Progress.start(3),
                        "own#3", NextStep.Progress.start(3));
        final Run run =
                new Run(
                        id,
                        base.story(),
                        base.to(),
                        base.mode(),
                        base.comment(),
                        base.coordinator(),
                        base.readingRounds(),
                        base.issueReadingRounds(),
                        base.repositories(),
                        base.since(),
                        base.offers(),
                        progress,
                        false,
                        false,
                        null,
                        places,
                        List.of(),
                        List.of());
        final Snapshot snapshot =
                new Snapshot(1, Map.of("own#100", run), Map.of(), Map.of(), Map.of(), Map.of());

        final var rows =
                Query.answer(
                                "SELECT issue, placeKind, place, decision, openPoints, reviewFindings,"
                                        + " reviewHeld, again FROM runIssues ORDER BY issue",
                                ModelViews.of(
                                        Fakes.board(),
                                        snapshot,
                                        ME,
                                        r -> "me",
                                        task -> null,
                                        List::of))
                        .rows();

        assertThat(rows)
                .containsExactly(
                        java.util.Arrays.asList(
                                "own#1",
                                "gate",
                                "gate:own/task-aaaa",
                                "RETURNED",
                                0L,
                                2L,
                                1L,
                                false),
                        java.util.Arrays.asList(
                                "own#2",
                                "pullRequest",
                                "https://example.org/pr/1",
                                null,
                                null,
                                null,
                                null,
                                false),
                        java.util.Arrays.asList(
                                "own#3",
                                "ownPullRequest",
                                "ownPullRequest:task-cccc",
                                null,
                                null,
                                null,
                                null,
                                false));
    }

    // A run is listed by when it started, not by how its time was written.
    @Test
    void runsAreListedByTheInstantTheyStartedAtWhateverOffsetWroteIt() {
        final Snapshot snapshot =
                new Snapshot(
                        1,
                        Map.of(
                                "own#100",
                                Fakes.run(Fakes.RUN_ME, "a", "2026-11-01T10:00:00+02:00"),
                                "own#200",
                                Fakes.run(Fakes.RUN_YOU, "b", "2026-11-01T09:00:00Z")),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of());

        final var rows =
                Query.answer(
                                "SELECT id FROM runs",
                                ModelViews.of(
                                        Fakes.board(),
                                        snapshot,
                                        ME,
                                        r -> "me",
                                        t -> null,
                                        List::of))
                        .rows();

        assertThat(rows).containsExactly(List.of(Fakes.RUN_ME), List.of(Fakes.RUN_YOU));
    }

    // An issue a store cannot date never matches a time question, whichever way it is asked.
    @Test
    void stateSinceIsATimeThatAnUndatedIssueNeverMatches() {
        final Instant since = Instant.parse("2026-10-15T08:00:00Z");
        final List<Issue> issues =
                List.of(
                        Fakes.issue("own#1", "Backlog", "S", null, null).withStateSince(since),
                        Fakes.issue("own#2", "Backlog", "S", null, null),
                        Fakes.issue("own#3", "Backlog", "S", null, null)
                                .withStateSince(Instant.parse("2026-11-20T08:00:00Z")));
        final Catalog catalog = catalogOf(Fakes.boardOf(issues, List.of()), noRuns());

        assertThat(
                        Query.answer(
                                        "SELECT id FROM issues WHERE stateSince < '2026-11-01T00:00:00Z'",
                                        catalog)
                                .rows())
                .containsExactly(List.of("own#1"));
        assertThat(Query.answer("SELECT id FROM issues WHERE stateSince IS NULL", catalog).rows())
                .containsExactly(List.of("own#2"));
        assertThat(
                        Query.answer(
                                        "SELECT id, stateSince FROM issues ORDER BY stateSince DESC",
                                        catalog)
                                .rows())
                .containsExactly(
                        java.util.Arrays.asList("own#2", null),
                        List.of("own#3", Instant.parse("2026-11-20T08:00:00Z")),
                        List.of("own#1", since));
        assertThat(Query.answer("SHOW COLUMNS FROM issues", catalog).rows())
                .anyMatch(row -> row.get(0).equals("stateSince") && row.get(1).equals("TIME"));
    }

    // Every column of every view, with its type and whether it may be null, is fixed here.
    @Test
    void everyColumnOfEveryViewHasItsNameTypeAndNullability() {
        final List<String> described = new ArrayList<>();
        for (final View view : catalog().views()) {
            for (final Column column : view.columns()) {
                described.add(
                        view.name()
                                + "."
                                + column.name()
                                + ":"
                                + column.type()
                                + ":"
                                + (column.nullable() ? "null" : "required"));
            }
        }

        assertThat(described)
                .containsExactly(
                        "issues.id:STRING:required",
                        "issues.repository:STRING:required",
                        "issues.title:STRING:required",
                        "issues.state:STRING:required",
                        "issues.stateSince:TIME:null",
                        "issues.size:STRING:null",
                        "issues.priority:STRING:null",
                        "issues.parent:STRING:null",
                        "issues.story:STRING:null",
                        "issues.storyState:STRING:null",
                        "issues.worker:STRING:required",
                        "issues.risk:STRING:required",
                        "issues.estimate:DECIMAL:null",
                        "issues.minutes:DECIMAL:null",
                        "issues.minutesLeft:DECIMAL:null",
                        "issues.openBlocker:STRING:null",
                        "issues.behindStory:BOOLEAN:required",
                        "issues.atWork:BOOLEAN:required",
                        "issues.labels:LIST:required",
                        "stories.id:STRING:required",
                        "stories.title:STRING:required",
                        "stories.state:STRING:required",
                        "stories.priority:STRING:required",
                        "stories.size:STRING:null",
                        "stories.issues:LIST:required",
                        "stories.issueCount:INTEGER:required",
                        "stories.issuesWhole:BOOLEAN:required",
                        "stories.closedAt:TIME:null",
                        "stories.minutesLeft:DECIMAL:null",
                        "stories.labels:LIST:required",
                        "stories.warnings:LIST:required",
                        "blockers.issue:STRING:required",
                        "blockers.blocker:STRING:required",
                        "blockers.blockerState:STRING:null",
                        "blockers.outside:BOOLEAN:required",
                        "blockers.open:BOOLEAN:required",
                        "breaches.rule:STRING:required",
                        "breaches.story:STRING:null",
                        "breaches.issues:LIST:required",
                        "breaches.words:STRING:required",
                        "runs.id:STRING:required",
                        "runs.story:STRING:required",
                        "runs.to:STRING:required",
                        "runs.mode:STRING:required",
                        "runs.coordinator:STRING:required",
                        "runs.since:TIME:null",
                        "runs.stopped:BOOLEAN:required",
                        "runs.halted:BOOLEAN:required",
                        "runs.saving:BOOLEAN:required",
                        "runs.readingRounds:INTEGER:required",
                        "runs.issues:INTEGER:required",
                        "runs.needYou:INTEGER:required",
                        "runs.offers:INTEGER:required",
                        "runs.started:INTEGER:required",
                        "runs.atWork:BOOLEAN:required",
                        "runs.comment:STRING:null",
                        "runs.held:INTEGER:null",
                        "runs.heldBack:LIST:null",
                        "runs.placeOffers:LIST:null",
                        "runIssues.run:STRING:required",
                        "runIssues.story:STRING:required",
                        "runIssues.issue:STRING:required",
                        "runIssues.rounds:INTEGER:required",
                        "runIssues.roundsMost:INTEGER:required",
                        "runIssues.stopped:BOOLEAN:required",
                        "runIssues.needsYou:BOOLEAN:required",
                        "runIssues.reason:STRING:required",
                        "runIssues.findings:INTEGER:required",
                        "runIssues.placeKind:STRING:null",
                        "runIssues.placeWaits:BOOLEAN:required",
                        "runIssues.decision:STRING:null",
                        "runIssues.openPoints:INTEGER:null",
                        "runIssues.reviewFindings:INTEGER:null",
                        "runIssues.reviewHeld:INTEGER:null",
                        "runIssues.again:BOOLEAN:required",
                        "runIssues.answer:STRING:null",
                        "runIssues.place:STRING:null",
                        "runIssues.task:STRING:null",
                        "runIssues.head:STRING:null",
                        "durations.repository:STRING:null",
                        "durations.size:STRING:required",
                        "durations.samples:INTEGER:required",
                        "durations.projectSamples:INTEGER:required",
                        "durations.median:DECIMAL:null",
                        "durations.p80:DECIMAL:null",
                        "durations.source:STRING:required",
                        "openWork.repository:STRING:required",
                        "openWork.state:STRING:required",
                        "openWork.issues:INTEGER:required",
                        "openWork.minutes:DECIMAL:required",
                        "openWork.unestimated:INTEGER:required",
                        "offers.run:STRING:required",
                        "offers.story:STRING:required",
                        "offers.offer:STRING:null",
                        "offers.repository:STRING:required",
                        "offers.role:STRING:null",
                        "offers.agent:STRING:required",
                        "offers.model:STRING:required",
                        "offers.mode:STRING:required",
                        "offers.status:STRING:required",
                        "offers.issues:INTEGER:required",
                        "offers.lead:BOOLEAN:required",
                        "offers.again:BOOLEAN:required",
                        "offers.since:TIME:null",
                        "offers.atWork:BOOLEAN:null",
                        "offers.fromPlace:BOOLEAN:null",
                        "offers.task:STRING:null",
                        "offers.container:STRING:null",
                        "offers.machine:STRING:null",
                        "plan.id:STRING:required",
                        "plan.state:STRING:required",
                        "plan.revision:INTEGER:required",
                        "plan.end:TIME:required",
                        "plan.tokens:INTEGER:required",
                        "placements.groupId:STRING:required",
                        "placements.lane:STRING:required",
                        "placements.subLane:STRING:null",
                        "placements.repository:STRING:null",
                        "placements.kind:STRING:required",
                        "placements.position:INTEGER:required",
                        "placements.reasonCode:STRING:required",
                        "placements.reasonText:STRING:required",
                        "planEvents.revision:INTEGER:required",
                        "planEvents.at:TIME:required",
                        "planEvents.kind:STRING:required",
                        "planEvents.makerKind:STRING:required",
                        "planEvents.makerRole:STRING:null",
                        "planEvents.makerTask:STRING:null",
                        "planEvents.reasonCode:STRING:required",
                        "planEvents.reasonText:STRING:required",
                        "planEvents.rule:STRING:null",
                        "planEvents.subject:STRING:required");
    }
}
