package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The stream's answers laid from the answer before and a frame's changed items equal the answers
 * mapped from each whole board, and the changes sent from them equal those sent from the whole
 * answers.
 */
class FrameAnswersTest {

    private static final String REPOSITORY = "repo-01";

    private static final List<String> STATES =
            List.of("Idea", "Backlog", "Implementing", "Finished");

    private static final Workflow WORKFLOW =
            new Workflow(STATES, List.of(new Workflow.Phase("All", STATES)), List.of("Finished"))
                    .marked(List.of("Implementing"), null);

    private static final BoardAnswers.Freshness FRESH =
            new BoardAnswers.Freshness(java.time.Instant.parse("2026-12-09T09:00:00Z"), null);

    /** The board's stories and issues as a test changes them, each kept as it is until changed. */
    private final Map<String, Story> stories = new LinkedHashMap<>();

    private final Map<String, Issue> issues = new LinkedHashMap<>();

    /** Issues on the board beside those by id: a second item of an id already there. */
    private final List<Issue> twice = new ArrayList<>();

    private final List<String> faults = new ArrayList<>();

    private List<UnlistedIssue> unlisted = List.of();

    private List<RepositoryWarning> warnings = List.of();

    private int revision;

    /** One change of the board, and whether it is laid on the answer before. */
    private record Step(String name, boolean laid, Runnable change) {}

    // Harm: a change laid on the answer before differs from the board it comes from, so the
    // window shows a moved issue in its old place, a story's issue in no story, a story in its
    // old rank, an issue counted under its old parent, or open
    // counts and rules the board no longer has, and nothing but a reconnect sets it right; or a
    // change meant to be laid is mapped whole, so a frame costs the whole board again.
    @Test
    void eachLaidAnswerEqualsTheWholeAnswerOfItsBoard() throws IOException {
        story(1, "Low", 10, 11);
        story(2, "High", 20);
        story(3, "Medium", 30);
        issue(10, "Idea", null, List.of(), 60.0, "High");
        issue(11, "Backlog", null, List.of(REPOSITORY + "#20"), 30.0, null);
        issue(12, "Idea", REPOSITORY + "#10", List.of(), null, null);
        issue(20, "Implementing", null, List.of(), null, "Medium");
        issue(30, "Backlog", null, List.of(), 45.0, null);
        issue(40, "Backlog", null, List.of(), null, null);
        issue(41, "Idea", null, List.of(), 15.0, null);
        issue(42, "Finished", null, List.of(), null, null);
        // A tree in no story: #52 under #51 under #50.
        issue(50, "Backlog", null, List.of(), 10.0, null);
        issue(51, "Idea", REPOSITORY + "#50", List.of(), null, null);
        issue(52, "Idea", REPOSITORY + "#51", List.of(), 5.0, "Low");

        final FrameAnswers frames = new FrameAnswers();
        final BoardChanges laidSent = new BoardChanges();
        final BoardChanges wholeSent = new BoardChanges();
        final Captured laidStream = new Captured();
        final Captured wholeStream = new Captured();
        org.fuin.porelo.contracts.planner.Board before =
                frame(frames, laidSent, wholeSent, laidStream, wholeStream, "the first board")
                        .board();
        assertThat(laidStream.event).as("the first event").startsWith("event:board");

        final List<Step> steps =
                List.of(
                        new Step("an issue moved", true, () -> move(10, "Backlog")),
                        // Its blocker done, issue #11 is no longer blocked.
                        new Step("a blocker done", true, () -> move(20, "Finished")),
                        new Step(
                                "a story's issue added",
                                true,
                                () -> {
                                    issue(21, "Backlog", null, List.of(), 20.0, "Highest");
                                    story(2, "High", 20, 21);
                                }),
                        // Issue #11 leaves its story and stands past the first state in none.
                        new Step("a story's issue removed", true, () -> story(1, "Low", 10)),
                        new Step("a story ranked", true, () -> rank(3, 0)),
                        new Step(
                                "an issue's parent changed",
                                true,
                                () -> reparent(12, REPOSITORY + "#30")),
                        new Step("a fault added", true, () -> faults.add("A file names no item")),
                        // Issue #41 moves within the issues in no story, behind #40 and #11.
                        new Step(
                                "an issue in no story moved", true, () -> move(41, "Implementing")),
                        new Step(
                                "an issue taken off the board",
                                true,
                                () -> issues.remove(REPOSITORY + "#40")),
                        new Step(
                                "a story added",
                                true,
                                () -> {
                                    issue(43, "Backlog", null, List.of(), 25.0, "High");
                                    story(4, "Low", 43);
                                }),
                        // Issue #43 stands in no story again.
                        new Step(
                                "a story holding an issue removed",
                                true,
                                () -> stories.remove(REPOSITORY + "#4")),
                        // Issue #51 and #52 below it come into story 3 under #30.
                        new Step(
                                "an issue with sub-issues moved under another parent",
                                true,
                                () -> reparent(51, REPOSITORY + "#30")),
                        new Step("a blocker added", true, () -> block(30, REPOSITORY + "#21")),
                        new Step("a blocker removed", true, () -> block(11)),
                        // Stories 3, 1, 2 stand 1, 2, 3: every place changes.
                        new Step("a story ranked past two others", true, () -> rank(3, 2)),
                        new Step(
                                "an issue offered outside the project",
                                true,
                                () ->
                                        unlisted =
                                                List.of(
                                                        new UnlistedIssue(
                                                                REPOSITORY + "#90",
                                                                REPOSITORY,
                                                                "An offered issue",
                                                                UnlistedIssue.Kind.ISSUE,
                                                                URI.create(
                                                                        "https://example.org/repo-01/90")))),
                        new Step(
                                "a repository warned",
                                true,
                                () ->
                                        warnings =
                                                List.of(
                                                        new RepositoryWarning(
                                                                REPOSITORY,
                                                                RepositoryWarning.TOPIC_LABELS,
                                                                List.of("tests"),
                                                                List.of(),
                                                                List.of(),
                                                                null))),
                        // A finished issue's minutes move the medians every issue's minutes read.
                        new Step(
                                "an issue finished with its minutes",
                                false,
                                () -> finish(30, 50.0)),
                        new Step(
                                "an issue moved after a whole answer",
                                true,
                                () -> move(43, "Idea")),
                        // A story that does not know all its issues turns off every no-story rule.
                        new Step("a story knowing some of its issues", false, () -> partly(2)),
                        new Step(
                                "a story knowing all its issues again",
                                false,
                                () -> story(2, "High", 20, 21)),
                        new Step("an id on two items", false, () -> twice(42)),
                        new Step(
                                "an id on one item again",
                                false,
                                () -> {
                                    twice.clear();
                                    issue(42, "Finished", null, List.of(), null, null);
                                }));
        for (final Step step : steps) {
            final int wholeBefore = frames.wholeAgain();
            step.change().run();
            final FrameAnswers.Answer laid =
                    frame(frames, laidSent, wholeSent, laidStream, wholeStream, step.name());
            assertThat(laidStream.event).as(step.name()).startsWith("event:change");
            assertThat(frames.wholeAgain() == wholeBefore)
                    .as("whether %s was laid on the answer before", step.name())
                    .isEqualTo(step.laid());
            if (step.laid()) {
                // Rows laid anew tell what they were laid on; rows unchanged are those sent.
                final @Nullable LaidRows<?> stories = laid.stories();
                final @Nullable LaidRows<?> noStory = laid.noStory();
                if (laid.board().stories().equals(before.stories())) {
                    assertThat(laid.board().stories())
                            .as("the stories, none changed, for %s", step.name())
                            .isSameAs(before.stories());
                } else {
                    assertThat(stories)
                            .as("what the stories changed, for %s", step.name())
                            .isNotNull();
                    assertThat(java.util.Objects.requireNonNull(stories).before())
                            .as("the stories laid on, for %s", step.name())
                            .isSameAs(before.stories());
                }
                if (laid.board().noStory().equals(before.noStory())) {
                    assertThat(laid.board().noStory())
                            .as("the issues in no story, none changed, for %s", step.name())
                            .isSameAs(before.noStory());
                } else {
                    assertThat(noStory)
                            .as("what the issues in no story changed, for %s", step.name())
                            .isNotNull();
                    assertThat(java.util.Objects.requireNonNull(noStory).before())
                            .as("the issues in no story laid on, for %s", step.name())
                            .isSameAs(before.noStory());
                }
            }
            before = laid.board();
        }
    }

    // Harm: the fifth measured issue of a size, one measured anew or one reopened changes what
    // every
    // open issue of the size is expected to take, and the board goes on showing the old minutes.
    @Test
    void theMinutesOfEveryIssueFollowASampleThatComesChangesOrGoes() throws IOException {
        issue(10, "Backlog", null, List.of(), null, null);
        for (int number = 21; number <= 24; number++) {
            issue(number, "Finished", null, List.of(), null, 10.0, null);
        }
        issue(25, "Implementing", null, List.of(), null, null);
        final FrameAnswers frames = new FrameAnswers();
        final BoardChanges laidSent = new BoardChanges();
        final BoardChanges wholeSent = new BoardChanges();
        final Captured laidStream = new Captured();
        final Captured wholeStream = new Captured();
        final List<@Nullable Double> minutes = new ArrayList<>();
        for (final Step step :
                List.of(
                        new Step("four measured", true, () -> {}),
                        new Step("a fifth finished", false, () -> finish(25, 40.0)),
                        new Step(
                                "three took longer",
                                false,
                                () -> {
                                    finish(21, 30.0);
                                    finish(22, 30.0);
                                    finish(23, 30.0);
                                }),
                        new Step("one reopened", false, () -> move(25, "Implementing")))) {
            step.change().run();
            minutes.add(
                    frame(frames, laidSent, wholeSent, laidStream, wholeStream, step.name())
                            .board()
                            .noStory()
                            .getFirst()
                            .minutesLeft());
        }
        assertThat(minutes)
                .as("what the open issue is expected to take after each step")
                .containsExactly(null, 10.0, 30.0, null);
    }

    // Harm: a story's move carries the sub-issues of its issues, and its preview names them as
    // targets, but the board shows them nowhere, neither in the story nor among the issues in no
    // story; the window finds no version for them, refuses every move of the story as changed
    // meanwhile, and the person never sees the sub-issue closed under an open state that a move
    // would set right.
    @Test
    void aStoryShowsTheSubIssuesOfItsIssuesWithTheirVersions() throws IOException {
        story(1, "Low", 10);
        issue(10, "Backlog", null, List.of(), 60.0, null);
        issue(12, "Idea", REPOSITORY + "#10", List.of(), 15.0, null);
        // #13 under #12: the tracker closed it while its state is an open one.
        issue(13, "Idea", REPOSITORY + "#12", List.of(), null, null);
        final Issue closed = held(13).withWarnings(List.of(Warning.closedUnderOpenState()));
        issues.put(closed.id(), closed);
        final FrameAnswers frames = new FrameAnswers();
        final BoardChanges laidSent = new BoardChanges();
        final BoardChanges wholeSent = new BoardChanges();
        final Captured laidStream = new Captured();
        final Captured wholeStream = new Captured();
        final org.fuin.porelo.contracts.planner.Board first =
                frame(frames, laidSent, wholeSent, laidStream, wholeStream, "the first board")
                        .board();
        assertThat(first.stories().getFirst().issues())
                .as("the story's issue, then the sub-issues below it at any depth, each once")
                .extracting(
                        org.fuin.porelo.contracts.planner.Issue::id,
                        org.fuin.porelo.contracts.planner.Issue::version)
                .containsExactly(
                        tuple(REPOSITORY + "#10", held(10).version().value()),
                        tuple(REPOSITORY + "#12", held(12).version().value()),
                        tuple(REPOSITORY + "#13", held(13).version().value()));
        assertThat(first.noStory()).as("the issues in no story").isEmpty();
        // A sub-issue moved is laid into its story as the whole answer shows it, minutes included.
        move(12, "Backlog");
        frame(frames, laidSent, wholeSent, laidStream, wholeStream, "a sub-issue moved");
        assertThat(frames.wholeAgain()).as("the sub-issue's move laid").isZero();
    }

    // Harm: the item a warning stands on is not the one that changed: a blocker opened again, a
    // sub-issue opened under its closed parent or an issue opened under its finished story leaves
    // the window without the warning, or shows it on after it was set right, until a reconnect.
    @Test
    void aChangedIssueBringsAndTakesTheWarningsOfWhatRestsOnIt() throws IOException {
        story(1, "Low", 10);
        finished(1);
        issue(10, "Finished", null, List.of(), null, null);
        issue(20, "Finished", null, List.of(REPOSITORY + "#10"), null, null);
        issue(30, "Finished", null, List.of(), null, null);
        issue(31, "Finished", REPOSITORY + "#30", List.of(), null, null);
        final FrameAnswers frames = new FrameAnswers();
        final BoardChanges laidSent = new BoardChanges();
        final BoardChanges wholeSent = new BoardChanges();
        final Captured laidStream = new Captured();
        final Captured wholeStream = new Captured();
        final Map<String, Runnable> changes = new LinkedHashMap<>();
        final Map<String, List<String>> broken = new LinkedHashMap<>();
        changes.put("the first board", () -> {});
        broken.put("the first board", List.of());
        changes.put("the blocker opened again", () -> move(10, "Backlog"));
        broken.put(
                "the blocker opened again",
                List.of("#1 StoryFinishedOverOpenIssue", "#20 IssueFinishedOverOpenBlocker"));
        changes.put("the sub-issue opened again", () -> move(31, "Idea"));
        broken.put(
                "the sub-issue opened again",
                List.of(
                        "#1 StoryFinishedOverOpenIssue",
                        "#20 IssueFinishedOverOpenBlocker",
                        "#30 IssueClosedOverOpenSubIssue"));
        changes.put("the blocker finished", () -> move(10, "Finished"));
        broken.put("the blocker finished", List.of("#30 IssueClosedOverOpenSubIssue"));
        changes.put(
                "the sub-issue taken to another parent", () -> reparent(31, REPOSITORY + "#10"));
        broken.put(
                "the sub-issue taken to another parent",
                List.of("#1 StoryFinishedOverOpenIssue", "#10 IssueClosedOverOpenSubIssue"));
        changes.put("the sub-issue off the board", () -> issues.remove(REPOSITORY + "#31"));
        broken.put("the sub-issue off the board", List.of());
        for (final Map.Entry<String, Runnable> change : changes.entrySet()) {
            change.getValue().run();
            final List<org.fuin.porelo.contracts.planner.RuleBreach> rules =
                    frame(frames, laidSent, wholeSent, laidStream, wholeStream, change.getKey())
                            .board()
                            .rules();
            assertThat(java.util.Objects.requireNonNull(rules))
                    .as("the warnings after %s", change.getKey())
                    .extracting(
                            breach ->
                                    breach.item().substring(REPOSITORY.length())
                                            + " "
                                            + breach.rule())
                    .containsExactlyElementsOf(
                            java.util.Objects.requireNonNull(broken.get(change.getKey())));
        }
        assertThat(frames.wholeAgain()).as("each change laid, none mapped whole").isZero();
    }

    /**
     * Maps the board as it stands both ways, checks the answers and what each stream sends equal,
     * and answers the laid answer.
     */
    private FrameAnswers.Answer frame(
            final FrameAnswers frames,
            final BoardChanges laidSent,
            final BoardChanges wholeSent,
            final Captured laidStream,
            final Captured wholeStream,
            final String step)
            throws IOException {
        final Board board = board();
        final FrameAnswers.Answer answer =
                frames.board(
                        board,
                        false,
                        org.fuin.porelo.planner.store.Tracker.LOCAL_REFUSED,
                        FRESH,
                        List.of(),
                        java.util.Map.of());
        final org.fuin.porelo.contracts.planner.Board laid = answer.board();
        final org.fuin.porelo.contracts.planner.Board whole =
                BoardAnswers.boardOf(
                        board,
                        false,
                        org.fuin.porelo.planner.store.Tracker.LOCAL_REFUSED,
                        FRESH,
                        List.of(),
                        org.fuin.porelo.planner.core.MinutesLeft.of(board),
                        java.util.Map.of());
        assertThat(laidStream.json(laid))
                .as("the laid answer's text, %s", step)
                .isEqualTo(wholeStream.json(whole));
        assertThat(laid).as("the laid answer, %s", step).isEqualTo(whole);
        assertThat(laidSent.send(laidStream, answer)).as("the laid answer sent, %s", step).isTrue();
        assertThat(wholeSent.send(wholeStream, whole))
                .as("the whole answer sent, %s", step)
                .isTrue();
        assertThat(laidStream.event + laidStream.data)
                .as("the event sent from the laid answer, %s", step)
                .isEqualTo(wholeStream.event + wholeStream.data);
        return answer;
    }

    private Board board() {
        revision++;
        final List<Issue> all = new ArrayList<>(issues.values());
        all.addAll(twice);
        return new Board(
                new Revision("r-" + revision),
                WORKFLOW,
                List.copyOf(stories.values()),
                all,
                ProjectRepository.named(List.of(REPOSITORY)),
                List.copyOf(faults),
                false,
                unlisted,
                warnings);
    }

    private void story(final int number, final String priority, final int... held) {
        final List<String> ids = new ArrayList<>();
        for (final int issue : held) {
            ids.add(REPOSITORY + "#" + issue);
        }
        final String id = REPOSITORY + "#" + number;
        stories.put(id, new Story(id, "Story " + number, "Idea", priority, null, ids, "", null));
    }

    /** Finishes the story, its issues as they are. */
    private void finished(final int number) {
        final String id = REPOSITORY + "#" + number;
        final Story was = java.util.Objects.requireNonNull(stories.get(id));
        stories.put(
                id,
                new Story(
                        id,
                        was.title(),
                        "Finished",
                        was.priority(),
                        was.size(),
                        was.issues(),
                        was.description(),
                        was.link()));
    }

    /** The story as one that does not know all the issues its head names. */
    private void partly(final int number) {
        final String id = REPOSITORY + "#" + number;
        final Story was = java.util.Objects.requireNonNull(stories.get(id));
        stories.put(
                id,
                new Story(
                        id,
                        was.title(),
                        was.state(),
                        was.priority(),
                        was.size(),
                        was.issues(),
                        was.description(),
                        was.link(),
                        false));
    }

    private void issue(
            final int number,
            final String state,
            final @Nullable String parent,
            final List<String> blockedBy,
            final @Nullable Double estimate,
            final @Nullable String priority) {
        issue(number, state, parent, blockedBy, estimate, null, priority);
    }

    private void issue(
            final int number,
            final String state,
            final @Nullable String parent,
            final List<String> blockedBy,
            final @Nullable Double estimate,
            final @Nullable Double minutes,
            final @Nullable String priority) {
        final String id = REPOSITORY + "#" + number;
        final Issue issue =
                new Issue(
                        id,
                        REPOSITORY,
                        "Issue " + number,
                        state,
                        "M",
                        blockedBy,
                        parent,
                        null,
                        "## What must be true\n\nThe board keeps its work.\n",
                        Worker.AGENT,
                        Risk.ORDINARY,
                        estimate,
                        minutes);
        issues.put(id, priority == null ? issue : issue.withPriority(priority));
    }

    private Issue held(final int number) {
        return java.util.Objects.requireNonNull(issues.get(REPOSITORY + "#" + number));
    }

    private void move(final int number, final String state) {
        issues.put(REPOSITORY + "#" + number, held(number).withState(state));
    }

    private void reparent(final int number, final String parent) {
        final Issue was = held(number);
        issue(
                number,
                was.state(),
                parent,
                was.blockedBy(),
                was.estimate(),
                was.minutes(),
                was.priority());
    }

    /** Gives the issue the blockers given, none to free it. */
    private void block(final int number, final String... blockers) {
        final Issue was = held(number);
        issue(
                number,
                was.state(),
                was.parent(),
                List.of(blockers),
                was.estimate(),
                was.minutes(),
                was.priority());
    }

    /** Finishes the issue with the minutes its work took. */
    private void finish(final int number, final double minutes) {
        final Issue was = held(number);
        issue(
                number,
                "Finished",
                was.parent(),
                was.blockedBy(),
                was.estimate(),
                minutes,
                was.priority());
    }

    /** Puts a second item of the issue's id on the board, both warned of it. */
    private void twice(final int number) {
        final Issue was = held(number).withWarnings(List.of(Warning.idTwice()));
        issues.put(was.id(), was);
        twice.add(was.withState("Idea"));
    }

    /** Moves a story to a place among the stories. */
    private void rank(final int number, final int place) {
        final String id = REPOSITORY + "#" + number;
        final Story story = java.util.Objects.requireNonNull(stories.remove(id));
        final List<Story> ranked = new ArrayList<>(stories.values());
        ranked.add(place, story);
        stories.clear();
        ranked.forEach(each -> stories.put(each.id(), each));
    }

    /** A stream's emitter that keeps the last event's name and data as the window reads them. */
    private static final class Captured extends SseEmitter {

        /** The text of the last event sent, without its data. */
        String event = "";

        /** The data of the last event sent. */
        String data = "";

        Captured() {
            super(0L);
        }

        String json(final Object value) {
            return AnswerJson.write(value);
        }

        /** Spring 7 writes an event's parts without its set-taking send: each event comes here. */
        @Override
        public void send(final SseEventBuilder event) throws IOException {
            send(event.build());
        }

        @Override
        public void send(final Set<DataWithMediaType> items) throws IOException {
            final StringBuilder text = new StringBuilder();
            final StringBuilder sent = new StringBuilder();
            for (final DataWithMediaType item : items) {
                if (item.getData() instanceof String line) {
                    text.append(line);
                } else {
                    sent.append(json(item.getData()));
                }
            }
            event = text.toString();
            data = sent.toString();
        }
    }

    @Test
    void aPreAnalysisWhoseStartWentOnChangesItsStorysRowOnABoardThatStays() {
        // Harm: the card says for good that its assistant is starting, and never leads to it.
        story(1, "Low");
        story(2, "Low");
        final FrameAnswers frames = new FrameAnswers();
        final Board board = board();
        final var starting = started("starting", null);
        final var running = started("started", "talk-1");
        final String id = REPOSITORY + "#1";

        frame(frames, board, Map.of(id, starting));
        final FrameAnswers.Answer next = frame(frames, board, Map.of(id, running));

        final LaidRows<?> laid = java.util.Objects.requireNonNull(next.stories());
        assertThat(laid.changed()).as("the one row changed").hasSize(1);
        assertThat(next.board().stories().getFirst().preAnalysis())
                .as("its start as it stands")
                .isEqualTo(running);
        assertThat(frame(frames, board, Map.of()).board().stories().getFirst().preAnalysis())
                .as("once it is over")
                .isNull();
        assertThat(frames.wholeAgain()).as("each laid, none mapped whole").isZero();
    }

    private static org.fuin.porelo.contracts.planner.StartedTask started(
            final String state, final @Nullable String container) {
        return new org.fuin.porelo.contracts.planner.StartedTask(
                "offer", "offer", state, container, null, null, null, null, null);
    }

    private static FrameAnswers.Answer frame(
            final FrameAnswers frames,
            final Board board,
            final Map<String, org.fuin.porelo.contracts.planner.StartedTask> starts) {
        final Map<String, PreAnalysisStart> laid = new java.util.HashMap<>();
        starts.forEach((story, task) -> laid.put(story, new PreAnalysisStart(story, task)));
        return frames.board(
                board,
                false,
                org.fuin.porelo.planner.store.Tracker.LOCAL_REFUSED,
                FRESH,
                List.of(),
                laid);
    }
}
