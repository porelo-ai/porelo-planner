package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.planner.Board;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ReadProgress;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** A project's boards streamed to a window as the project's remote changes. */
class EventsStreamTest {

    // Counted once its blank line is written: the emitter writes an event's fields one by one.
    private static final Pattern BOARD =
            Pattern.compile("event:(?:board|change)\\nid:([^\\n]+)\\ndata:[^\\n]+\\n\\n");

    private static final String SOURCE = "{\"repository\": \"git@example.org:a/porelo-store.git\"}";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir Path dir;

    /** The HTTP stream carries a whole baseline and a delta for a change made elsewhere. */
    @Test
    void aWindowGetsTheBoardAndThenAChangeMadeElsewhere() throws Exception {
        // A window that never hears of a change shows a board that is no longer true.
        try (FixtureProject project = FixtureProject.serve(dir);
                Followed followed = Followed.of(project)) {
            final MockMvc mvc = mvc(project, followed.projects(), followed.changes());
            final MvcResult stream = mvc.perform(get("/projects/alpha/events")).andReturn();
            final MockHttpServletResponse events = stream.getResponse();
            within(() -> boards(events) >= 1, "the first board", events);
            final String first = lastRevision(events);
            assertThat(events.getContentAsString())
                    .as("the first board's data")
                    .containsPattern(
                            "\"stories\":\\[\\{\"version\":\"[0-9a-f]{64}\",\"id\":\"porelo-store#7\"")
                    .contains("\"kind\":\"WORKING\"");
            assertThat(events.getContentAsString())
                    .as("the project's repositories, which the window offers a new issue in")
                    .contains("\"repositories\":[\"porelo-store\"]");

            project.changeElsewhere();
            // A local directory's refresh reads the directory before it answers, so its answer
            // names the change's revision, which the stream tells too.
            final String refreshed =
                    mvc.perform(post("/projects/alpha/refresh"))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            within(() -> boards(events) >= 2, "a change after the edit", events);
            assertThat(events.getContentAsString())
                    .as("only the first answer is a whole board")
                    .containsOnlyOnce("event:board")
                    .contains("event:change");
            assertThat(lastRevision(events)).as("the change's revision").isNotEqualTo(first);
            assertThat(refreshed).as("the refresh's revision").contains(lastRevision(events));
            assertThat(events.getContentAsString())
                    .as("the second board's story, now derived from the issue in Review")
                    .contains("\"state\":\"Review\"");
            within(
                    () -> content(events).contains(": keep-alive"),
                    "a keep-alive while nothing changes",
                    events);

            mvc.perform(post("/projects/alpha/refresh")).andExpect(status().isOk());
            assertThat(boards(events)).as("no event for a read with nothing new").isEqualTo(2);

            final MvcResult reconnected =
                    mvc.perform(
                                    get("/projects/alpha/events")
                                            .header("Last-Event-ID", lastRevision(events)))
                            .andReturn();
            within(
                    () -> boards(reconnected.getResponse()) >= 1,
                    "a whole board after reconnecting",
                    reconnected.getResponse());
            assertThat(reconnected.getResponse().getContentAsString())
                    .as("a reconnect ignores its last id and gets the current whole board")
                    .contains("event:board", "\"stories\"", "\"noStory\"")
                    .doesNotContain("event:change");
            reconnected.getRequest().getAsyncContext().complete();

            // Ended at once, not at the next keep-alive: a window gone must not hold its stream.
            stream.getRequest().getAsyncContext().complete();
            assertThat(followed.changes().followedProjects())
                    .as("the project polled once its last window went")
                    .isZero();
        }
    }

    @Test
    void anUnknownProjectIsRefusedBeforeAnyStreamStarts() throws Exception {
        // A stream that starts and stays silent would look like a board that never changes.
        try (FixtureProject project = FixtureProject.serve(dir);
                Followed followed = Followed.of(project)) {
            final MockMvc mvc = mvc(project, followed.projects(), followed.changes());
            mvc.perform(get("/projects/beta/events").accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(status().isNotFound())
                    .andExpect(
                            MockMvcResultMatchers.content()
                                    .contentType(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.type").value("urn:porelo-planner:NoSuchProject"));
            mvc.perform(post("/projects/beta/refresh"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.type").value("urn:porelo-planner:NoSuchProject"));
            assertThat(followed.changes().followedProjects()).as("nothing followed").isZero();
        }
    }

    /** A connection always establishes its complete baseline. */
    @Test
    void theFirstFrameIsWholeAndAReconnectStartsWholeAgain() throws IOException {
        // Harm: a reconnect applies a partial answer to a board it no longer holds.
        final Board board =
                answer(
                        storeBoard(
                                "first",
                                List.of(story("ST1", "AA1")),
                                List.of(issue("AA1", "Ready"), issue("AB1", "Review"))));
        final CapturingEmitter first = new CapturingEmitter();
        final BoardChanges stream = new BoardChanges();
        assertThat(stream.send(first, board)).as("the initial board is sent").isTrue();
        assertThat(first.frames.getFirst())
                .as("the first event's name")
                .startsWith("event:board\n");
        assertThat(first.data(0))
                .as("the complete board including noStory")
                .isEqualTo(AnswerMvc.tree(board));
        assertThat(stream.send(first, board)).as("an identical answer sends nothing").isFalse();
        final CapturingEmitter reconnected = new CapturingEmitter();
        new BoardChanges().send(reconnected, board);
        assertThat(reconnected.frames)
                .as("a reconnect starts from the whole board")
                .containsExactlyElementsOf(first.frames);
    }

    /** An issue move replaces its story and the board counts. */
    @Test
    void anIssuesMoveSendsOnlyItsStoryAndTheCountsThatChanged() throws IOException {
        // Harm: a partial update drops the moved issue or silently leaves stale board counts.
        final List<Story> stories = List.of(story("ST1", "AA1"), story("ST2", "AB1"));
        final Board before =
                answer(
                        storeBoard(
                                "first",
                                stories,
                                List.of(issue("AA1", "Ready"), issue("AB1", "Ready"))));
        final Board after =
                answer(
                        storeBoard(
                                "second",
                                stories,
                                List.of(issue("AA1", "Review"), issue("AB1", "Ready"))));
        final CapturingEmitter events = changes(before, after);
        final JsonNode delta = events.data(1);
        assertThat(events.frames.get(1))
                .as("a delta event follows the board")
                .startsWith("event:change\n");
        assertThat(delta.path("stories").size()).as("only the affected story").isEqualTo(1);
        assertThat(delta.at("/stories/0/id").asString()).as("the affected story").isEqualTo("ST1");
        assertThat(delta.at("/stories/0/issues/0/state").asString())
                .as("the moved issue")
                .isEqualTo("Review");
        final Set<String> members = new java.util.TreeSet<>();
        delta.properties().forEach(field -> members.add(field.getKey()));
        assertThat(members)
                .as("only the changed story beside the patch envelope")
                .containsExactlyInAnyOrder(
                        "frame",
                        "after",
                        "before",
                        "revision",
                        "stories",
                        "removedStories",
                        "noStory",
                        "removedIssues");
        assertThat(delta.has("states")).as("unchanged workflow omitted").isFalse();
        assertThat(delta.has("storyOrder")).as("unchanged story order omitted").isFalse();
        assertThat(apply(events.data(0), delta))
                .as("applying the delta recovers the whole board")
                .isEqualTo(AnswerMvc.tree(after));
    }

    /** Story membership and order survive a patch. */
    @Test
    void newAndRemovedStoriesAndAnOrderOnlyChangeAreApplied() throws IOException {
        // Harm: an added or removed story is lost, or a changed order is never seen.
        final Board before =
                answer(storeBoard("first", List.of(story("ST1"), story("ST2")), List.of()));
        final Board after =
                answer(storeBoard("second", List.of(story("ST3"), story("ST2")), List.of()));
        final CapturingEmitter events = changes(before, after);
        assertThat(events.data(1).path("removedStories"))
                .as("the removed story")
                .isEqualTo(JSON.valueToTree(List.of("ST1")));
        assertThat(events.data(1).path("storyOrder"))
                .as("the complete new story order")
                .isEqualTo(JSON.valueToTree(List.of("ST3", "ST2")));
        assertThat(apply(events.data(0), events.data(1)))
                .as("added and removed stories applied")
                .isEqualTo(AnswerMvc.tree(after));
        final Board reordered =
                answer(storeBoard("third", List.of(story("ST2"), story("ST3")), List.of()));
        final CapturingEmitter order = changes(after, reordered);
        assertThat(order.data(1).path("stories").isEmpty())
                .as("no story changed in an order-only update")
                .isTrue();
        assertThat(apply(order.data(0), order.data(1)))
                .as("the order-only delta applied")
                .isEqualTo(AnswerMvc.tree(reordered));
    }

    /** Unassigned issue membership and content survive patches. */
    @Test
    void issuesEnterChangeAndLeaveNoStory() throws IOException {
        // Harm: an unassigned issue disappears or stays visible after joining a story.
        final List<Issue> issues = List.of(issue("AA1", "Ready"), issue("AB1", "Review"));
        final Board assigned = answer(storeBoard("first", List.of(story("ST1", "AA1")), issues));
        final Board unassigned = answer(storeBoard("second", List.of(story("ST1")), issues));
        final CapturingEmitter left = changes(assigned, unassigned);
        assertThat(left.data(1).at("/noStory/0/id").asString())
                .as("the issue entering no story")
                .isEqualTo("AA1");
        assertThat(apply(left.data(0), left.data(1)))
                .as("the issue leaving its story applied")
                .isEqualTo(AnswerMvc.tree(unassigned));
        final Board moved =
                answer(
                        storeBoard(
                                "third",
                                List.of(story("ST1")),
                                List.of(issue("AA1", "Review"), issue("AB1", "Review"))));
        final CapturingEmitter changed = changes(unassigned, moved);
        assertThat(changed.data(1).path("noStory").size())
                .as("only the changed unassigned issue")
                .isEqualTo(1);
        assertThat(apply(changed.data(0), changed.data(1)))
                .as("the unassigned move applied")
                .isEqualTo(AnswerMvc.tree(moved));
        final Board reordered =
                answer(
                        storeBoard(
                                "fourth",
                                List.of(story("ST1")),
                                List.of(issue("AB1", "Review"), issue("AA1", "Review"))));
        final CapturingEmitter order = changes(moved, reordered);
        assertThat(order.data(1).path("noStory").isEmpty())
                .as("unchanged rows need no replacement")
                .isTrue();
        assertThat(order.data(1).path("noStoryOrder"))
                .as("the new unassigned issue order")
                .isEqualTo(JSON.valueToTree(List.of("AB1", "AA1")));
        assertThat(apply(order.data(0), order.data(1)))
                .as("unassigned order-only delta applied")
                .isEqualTo(AnswerMvc.tree(reordered));
        final CapturingEmitter joined = changes(unassigned, assigned);
        assertThat(joined.data(1).path("removedIssues"))
                .as("the issue leaving no story")
                .isEqualTo(JSON.valueToTree(List.of("AA1")));
        assertThat(apply(joined.data(0), joined.data(1)))
                .as("the issue joining its story applied")
                .isEqualTo(AnswerMvc.tree(assigned));
    }

    /** The board includes the existing unassigned issue answer. */
    @Test
    void theBoardsNoStoryEqualsTheIssueListAtItsRevision() {
        // Harm: the window needs another read or gets a different set or order of unassigned
        // issues.
        final org.fuin.porelo.planner.store.Board board =
                storeBoard(
                        "first",
                        List.of(story("ST1", "AA1")),
                        List.of(
                                issue("AB1", "Review"),
                                issue("AA1", "Ready"),
                                issue("AC1", "Ready")));
        final PlanningStore store = store(new AtomicReference<>(board));
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        try (ChangesRegistry registry =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor())) {
            projects.put("alpha", "source", null);
            final var listed =
                    new BoardController(projects.tracker(), registry)
                            .issues(
                                    "alpha",
                                    "none",
                                    new org.springframework.mock.web.MockHttpServletRequest());
            final Board whole = answer(board);
            assertThat(whole.revision()).as("the same revision").isEqualTo(listed.revision());
            assertThat(whole.noStory())
                    .as("the same unassigned issues in the same order")
                    .containsExactlyElementsOf(listed.issues());
            assertThat(whole.noStory()).as("unassigned rows are present").hasSize(2);
        }
    }

    /** The board's freshness reaches the window by a change, and its loss by a whole board. */
    @Test
    void aFailedLookComesAsAChangeAndALookThatAnswersAfterItAsAWholeBoard() throws IOException {
        // Harm: a window keeps showing a failed look the tracker has since answered, since a
        // change can say a member's new value but never that the member went away.
        final Board confirmed = answer(storeBoard("same", List.of(story("ST1")), List.of()));
        final ObjectNode failedTree = (ObjectNode) AnswerMvc.tree(confirmed);
        failedTree.put("confirmedAt", "2026-12-09T09:00:00Z");
        failedTree.set(
                "lookFailure",
                AnswerMvc.tree(
                        SerializationCheck.sample(
                                org.fuin.porelo.contracts.planner.LookFailure.class)));
        final Board failed = board(failedTree);
        final ObjectNode answeredTree = failedTree.deepCopy();
        answeredTree.remove("lookFailure");
        answeredTree.put("confirmedAt", "2026-12-09T09:05:00Z");
        final Board answered = board(answeredTree);
        final CapturingEmitter events = new CapturingEmitter();
        final BoardChanges stream = new BoardChanges();
        stream.send(events, confirmed);
        stream.send(events, failed);
        stream.send(events, answered);
        stream.send(events, failed);

        assertThat(events.frames.get(1))
                .as("the failed look follows as a change")
                .startsWith("event:change\n");
        assertThat(apply(events.data(0), events.data(1)))
                .as("the failed look applied")
                .isEqualTo(AnswerMvc.tree(failed));
        assertThat(events.frames.get(2))
                .as("the look that answered clears the failure by a whole board")
                .startsWith("event:board\n");
        assertThat(events.data(2))
                .as("the whole board without the failure")
                .isEqualTo(AnswerMvc.tree(answered));
        assertThat(events.data(3).path("after").asLong())
                .as("a change after a whole board follows its frame 0")
                .isZero();
        assertThat(apply(events.data(2), events.data(3)))
                .as("the next failure applied over the whole board")
                .isEqualTo(AnswerMvc.tree(failed));
    }

    // Harm: the time of the last look moves on with every look, so a frame made for a changed run
    // would send the board along for that time alone.
    @Test
    void aLaterConfirmationAloneSendsNoEventAndComesWithTheNextChange() throws IOException {
        final Board before = answer(storeBoard("same", List.of(story("ST1")), List.of()));
        final ObjectNode later = (ObjectNode) AnswerMvc.tree(before);
        later.put("confirmedAt", "2026-12-09T09:05:00Z");
        final ObjectNode faulty = later.deepCopy();
        faulty.withArray("faults").add("A file names no item");
        final CapturingEmitter events = new CapturingEmitter();
        final BoardChanges stream = new BoardChanges();
        stream.send(events, before);
        assertThat(stream.send(events, board(later))).as("the later confirmation sent").isFalse();
        assertThat(stream.send(events, board(faulty))).as("the next change sent").isTrue();
        assertThat(events.data(1).path("confirmedAt").asString())
                .as("the time the next change carries")
                .isEqualTo("2026-12-09T09:05:00Z");
    }

    /** A same-revision change of the board has a consecutive connection frame. */
    @Test
    void aChangeBesideTheItemsKeepsTheRevisionAndCountsOnlySentFrames() throws IOException {
        // Harm: a same-revision change is dropped or suppressed frames break the client's sequence.
        final Board before = answer(storeBoard("same", List.of(story("ST1")), List.of()));
        final ObjectNode changed = (ObjectNode) AnswerMvc.tree(before);
        changed.withArray("faults").add("A file names no item");
        final Board after = board(changed);
        final CapturingEmitter events = new CapturingEmitter();
        final BoardChanges stream = new BoardChanges();
        stream.send(events, before);
        stream.send(events, before);
        stream.send(events, after);
        stream.send(events, after);
        stream.send(events, before);
        assertThat(events.frames).as("only real answer changes").hasSize(3);
        for (int index = 1; index < 3; index++) {
            assertThat(events.data(index).path("frame").asLong())
                    .as("consecutive sent frame")
                    .isEqualTo(index);
            assertThat(events.data(index).path("after").asLong())
                    .as("the preceding sent frame")
                    .isEqualTo(index - 1);
            assertThat(events.data(index).path("before").asString())
                    .as("the preceding revision")
                    .isEqualTo("same");
            assertThat(events.data(index).path("revision").asString())
                    .as("unchanged store revision")
                    .isEqualTo("same");
        }
        assertThat(apply(events.data(0), events.data(1)))
                .as("same-revision update applied")
                .isEqualTo(AnswerMvc.tree(after));
    }

    /** A change that arrives as a background read fails is sent, and the failure is told too. */
    @Test
    void aChangeAndAFailedBackgroundReadInOneStepDeliverTheChangeAndTheFailure() throws Exception {
        // Harm: the window never learns the read failed, so its bar and held Reload stay.
        final AtomicReference<org.fuin.porelo.planner.store.Board> current =
                new AtomicReference<>(oneIssue("r1", "Ready"));
        final AtomicReference<ReadProgress> progress = new AtomicReference<>();
        final CountDownLatch release = new CountDownLatch(1);
        final PlanningStore store =
                new PlanningStore() {
                    /** Answers the board held by this in-memory store. */
                    @Override
                    public org.fuin.porelo.planner.store.Board board() {
                        return current.get();
                    }

                    /** Reads on the planner's schedule without a wait. */
                    @Override
                    public org.fuin.porelo.planner.store.Board poll() {
                        return board();
                    }

                    /** Reads for as long as the test holds it, then fails. */
                    @Override
                    public org.fuin.porelo.planner.store.Board refresh() {
                        progress.set(new ReadProgress(Instant.now(), 0, null, null, "reload"));
                        try {
                            if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "release was not counted down within 30 s");
                            }
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        progress.set(null);
                        throw new StoreException.Unreachable("porelo-store", "bad gateway");
                    }

                    /** Answers that its whole read goes on alone. */
                    @Override
                    public boolean reloadsAlone() {
                        return true;
                    }

                    /** Answers the read's progress while the read is held. */
                    @Override
                    public Optional<ReadProgress> reading() {
                        return Optional.ofNullable(progress.get());
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        try (ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor())) {
            final MockMvc mvc =
                    MockMvcBuilders.standaloneSetup(
                                    new BoardController(projects.tracker(), changes),
                                    new EventsController(
                                            projects,
                                            changes,
                                            Duration.ofHours(1),
                                            new TaskHelds()))
                            .setMessageConverters(AnswerMvc.converters())
                            .setControllerAdvice(new Problems(projects.tracker()))
                            .build();
            GivenInTests.give(projects, "alpha", SOURCE);
            final MockHttpServletResponse events =
                    mvc.perform(get("/projects/alpha/events")).andReturn().getResponse();
            within(() -> boards(events) >= 1, "the first board", events);

            // The first scheduled poll ends before the Reload: one that waited behind it would
            // succeed right after it failed and clear the failure before it is seen.
            within(() -> changes.readEnds("alpha").all() >= 1, "the first scheduled poll", events);

            // The stream sees the read under way when a change wakes it.
            mvc.perform(post("/projects/alpha/refresh")).andExpect(status().isOk());
            within(() -> progress.get() != null, "the background read", events);
            current.set(oneIssue("r2", "Review"));
            changes.saved("alpha");
            within(() -> boards(events) >= 2, "the change while the read runs", events);

            // The read fails and the next change follows it before the stream wakes again.
            release.countDown();
            within(() -> changes.lastFailure("alpha").isPresent(), "the failed read", events);
            current.set(oneIssue("r3", "Done"));
            changes.saved("alpha");
            within(
                    () -> boards(events) >= 3 && content(events).contains("\"state\":\"failed\""),
                    "the change and the failed read",
                    events);

            assertThat(content(events))
                    .as("the failure is told once, with its problem")
                    .containsOnlyOnce("\"state\":\"failed\"")
                    .contains("\"problem\":\"Unreachable\"", "bad gateway")
                    .doesNotContain("\"state\":\"done\"");
            assertThat(boards(events)).as("the first board and two changes").isEqualTo(3);
        }
    }

    /** A Reload whose whole read begins and ends between two steps of the stream is told done. */
    @Test
    void aReloadThatEndsBetweenTwoStepsAndChangesNothingIsToldDone() throws Exception {
        // Harm: a quick Reload that finds nothing new is never told on the stream, since no step
        // saw its read run, so the window's Reload bar stands until its own fallback and the
        // person cannot tell whether the read ended.
        final AtomicReference<org.fuin.porelo.planner.store.Board> current =
                new AtomicReference<>(oneIssue("r1", "Ready"));
        final AtomicInteger reads = new AtomicInteger();
        final PlanningStore store = reloading(current, reads, null);
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        try (ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor())) {
            final MockMvc mvc = streams(projects, changes, Duration.ofSeconds(1));
            final MockHttpServletResponse events =
                    mvc.perform(get("/projects/alpha/events")).andReturn().getResponse();
            within(() -> boards(events) >= 1, "the first board", events);

            final long asked = System.nanoTime();
            mvc.perform(post("/projects/alpha/refresh")).andExpect(status().isOk());
            within(() -> reads.get() == 1, "the Reload's read", events);
            within(
                    () -> content(events).contains("\"state\":\"done\""),
                    "the Reload told done",
                    events);
            assertThat(Duration.ofNanos(System.nanoTime() - asked))
                    .as("the Reload told within a step of its end, not at a later poll")
                    .isLessThan(Duration.ofSeconds(4));
            assertThat(content(events))
                    .as(
                            "the Reload's end, told once, with no board for a read that changed nothing")
                    .containsOnlyOnce("\"state\":\"done\"")
                    .doesNotContain("\"state\":\"failed\"");
            assertThat(boards(events)).as("the first board alone").isEqualTo(1);
        }
    }

    /** A Reload whose read changed the board is told by that board alone. */
    @Test
    void aReloadThatChangesTheBoardIsToldByItsBoardAlone() throws Exception {
        // Harm: the window is told a Reload ended twice, with its board and then with done a
        // step later, and takes the second as another Reload's end.
        final AtomicReference<org.fuin.porelo.planner.store.Board> current =
                new AtomicReference<>(oneIssue("r1", "Ready"));
        final AtomicInteger reads = new AtomicInteger();
        final PlanningStore store = reloading(current, reads, oneIssue("r2", "Review"));
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        try (ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor())) {
            final MockMvc mvc = streams(projects, changes, Duration.ofSeconds(1));
            final MockHttpServletResponse events =
                    mvc.perform(get("/projects/alpha/events")).andReturn().getResponse();
            within(() -> boards(events) >= 1, "the first board", events);

            mvc.perform(post("/projects/alpha/refresh")).andExpect(status().isOk());
            within(() -> boards(events) >= 2, "the Reload's board", events);
            // Three steps of the stream, past any step its read's end could be counted in.
            Thread.sleep(3_000);
            assertThat(content(events))
                    .as("no end told beside the Reload's board")
                    .doesNotContain("\"state\":\"done\"")
                    .doesNotContain("\"state\":\"failed\"");
            assertThat(boards(events)).as("the first board and the Reload's").isEqualTo(2);
        }
    }

    @Test
    void workRulesEditedAloneReachTheWindowByTheWorkAndLeaveTheBoardAlone() throws Exception {
        // Harm: an edit of the work rules leaves the window ordering work by the rules from
        // before, or makes the tracker tell a board in which nothing changed.
        final AtomicReference<org.fuin.porelo.planner.store.Board> current =
                new AtomicReference<>(oneIssue("r1", "Ready"));
        final AtomicReference<Work> rules = new AtomicReference<>(new Work(Map.of(), List.of()));
        final Projects projects =
                TestProjects.of(
                        Openers.ruled(
                                () ->
                                        new PlanningStore() {
                                            /** Answers the board held by this in-memory store. */
                                            @Override
                                            public org.fuin.porelo.planner.store.Board board() {
                                                return current.get();
                                            }

                                            /** Keeps the current board on refresh. */
                                            @Override
                                            public org.fuin.porelo.planner.store.Board refresh() {
                                                return board();
                                            }
                                        },
                                rules::get));
        try (ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofMillis(300),
                        Executors.newSingleThreadScheduledExecutor())) {
            final MockMvc mvc = streams(projects, changes, Duration.ofMillis(500));
            final MockHttpServletResponse events =
                    mvc.perform(get("/projects/alpha/events")).andReturn().getResponse();
            within(() -> boards(events) >= 1, "the first board", events);

            rules.set(new Work(Map.of(), List.of("a rule at fault")));
            within(() -> works(events).size() >= 2, "the edit of the rules", events);

            final List<JsonNode> works = works(events);
            assertThat(works.get(0).path("rules").asString()).as("their digest").hasSize(64);
            assertThat(works.get(1).path("rules").asString())
                    .as("another digest")
                    .hasSize(64)
                    .isNotEqualTo(works.get(0).path("rules").asString());
            assertThat(works.get(1).path("revision").asString()).isEqualTo("r1");
            assertThat(works.get(1).path("frame").asLong()).isEqualTo(1);
            assertThat(content(events))
                    .as("no board told, and no rule's words")
                    .doesNotContain("event:change", "a rule at fault");
        }
    }

    @Test
    void aBoardIsToldThoughTheRunsCannotBeReadAndItsRevisionIsFollowedByTheirWork()
            throws Exception {
        // Harm: work rules or a work record that cannot be read end the tracker's stream, or leave
        // a window waiting for the work of the board it already holds.
        final AtomicReference<org.fuin.porelo.planner.store.Board> current =
                new AtomicReference<>(oneIssue("r1", "Ready"));
        final java.util.concurrent.atomic.AtomicBoolean broken =
                new java.util.concurrent.atomic.AtomicBoolean();
        try (WorkRecord records = new WorkRecord(Map.of(), true)) {
            final Projects projects =
                    TestProjects.of(
                            Openers.ruled(
                                    () -> store(current),
                                    () -> {
                                        if (broken.get()) {
                                            throw new IllegalStateException("no rules");
                                        }
                                        return new Work(Map.of(), List.of());
                                    }),
                            records);
            try (ChangesRegistry changes =
                    new ChangesRegistry(
                            projects.tracker(),
                            Duration.ofHours(1),
                            Executors.newSingleThreadScheduledExecutor())) {
                final MockMvc mvc = streams(projects, changes, Duration.ofMillis(500));
                final MockHttpServletResponse events =
                        mvc.perform(get("/projects/alpha/events")).andReturn().getResponse();
                within(() -> works(events).size() == 1, "the first work", events);

                broken.set(true);
                current.set(oneIssue("r2", "Review"));
                changes.saved("alpha");
                within(() -> works(events).size() >= 2, "the work without its rules", events);
                broken.set(false);
                records.close();
                current.set(oneIssue("r3", "Done"));
                changes.saved("alpha");
                within(() -> works(events).size() >= 3, "the work without its record", events);

                assertThat(lastRevision(events)).as("the board went on").isEqualTo("r3");
                final List<JsonNode> works = works(events);
                assertThat(works.stream().map(work -> work.path("revision").asString()))
                        .as("each board's revision named by the work after it")
                        .containsExactly("r1", "r2", "r3");
                assertThat(works.get(2).path("unavailable").asString()).isNotEmpty();
                assertThat(works.get(2).has("stories")).as("no run told as none").isFalse();
            }
        }
    }

    /** The planner's own polls that change nothing tell the window nothing. */
    @Test
    void aPollThatChangesNothingSendsNoDone() throws Exception {
        // Harm: every timed poll tells the window a read ended, so the window ends a Reload
        // bar the person's own Reload still runs, or flickers one at every poll.
        final AtomicReference<org.fuin.porelo.planner.store.Board> current =
                new AtomicReference<>(oneIssue("r1", "Ready"));
        final AtomicInteger polls = new AtomicInteger();
        final PlanningStore store =
                new PlanningStore() {
                    /** Answers the board held by this in-memory store. */
                    @Override
                    public org.fuin.porelo.planner.store.Board board() {
                        return current.get();
                    }

                    /** Counts each timed poll, which finds nothing new. */
                    @Override
                    public org.fuin.porelo.planner.store.Board poll() {
                        polls.incrementAndGet();
                        return board();
                    }

                    /** Keeps the current board on refresh. */
                    @Override
                    public org.fuin.porelo.planner.store.Board refresh() {
                        return board();
                    }
                };
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        try (ChangesRegistry changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofMillis(300),
                        Executors.newSingleThreadScheduledExecutor())) {
            final MockMvc mvc = streams(projects, changes, Duration.ofMillis(500));
            final MockHttpServletResponse events =
                    mvc.perform(get("/projects/alpha/events")).andReturn().getResponse();
            within(() -> boards(events) >= 1, "the first board", events);
            within(() -> polls.get() >= 5, "five timed polls", events);
            // A step past the last poll counted.
            Thread.sleep(1_000);
            assertThat(content(events))
                    .as("no read's end told for polls that changed nothing")
                    .doesNotContain("\"state\":\"done\"")
                    .doesNotContain("event:load");
            assertThat(boards(events)).as("the first board alone").isEqualTo(1);
        }
    }

    /**
     * A store whose whole read goes on alone, ends at once and tells no progress, holding the board
     * it finds: the next one given, or the one it held.
     */
    private static PlanningStore reloading(
            final AtomicReference<org.fuin.porelo.planner.store.Board> current,
            final AtomicInteger reads,
            final org.fuin.porelo.planner.store.@org.jspecify.annotations.Nullable Board found) {
        return new PlanningStore() {
            /** Answers the board held by this in-memory store. */
            @Override
            public org.fuin.porelo.planner.store.Board board() {
                return current.get();
            }

            /** Reads on the planner's schedule without a wait, finding nothing new. */
            @Override
            public org.fuin.porelo.planner.store.Board poll() {
                return board();
            }

            /** Reads the whole board at once, too quick for any step of a stream to see. */
            @Override
            public org.fuin.porelo.planner.store.Board refresh() {
                if (found != null) {
                    current.set(found);
                }
                reads.incrementAndGet();
                return board();
            }

            /** Answers that its whole read goes on alone. */
            @Override
            public boolean reloadsAlone() {
                return true;
            }
        };
    }

    /** The board and events endpoints over the projects given, the project alpha given. */
    private static MockMvc streams(
            final Projects projects, final ChangesRegistry changes, final Duration keepAlive) {
        final MockMvc mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes),
                                new EventsController(projects, changes, keepAlive, new TaskHelds()))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", SOURCE);
        return mvc;
    }

    /** A reader can skip intermediate store frames without losing changes. */
    @Test
    void aSlowReaderAppliesOneDeltaCoveringEverySkippedFrame() throws Exception {
        // Harm: changes in skipped frames are lost when the reader resumes from its older board.
        final List<Story> stories = List.of(story("ST1", "AA1"), story("ST2", "AB1"));
        final AtomicReference<org.fuin.porelo.planner.store.Board> current =
                new AtomicReference<>(
                        storeBoard(
                                "first",
                                stories,
                                List.of(issue("AA1", "Ready"), issue("AB1", "Ready"))));
        final Changes changes = new Changes(store(current), () -> {});
        try (Changes.Subscription reader = changes.subscribe()) {
            final CapturingEmitter events = new CapturingEmitter();
            final BoardChanges stream = new BoardChanges();
            stream.send(events, answer(reader.first()));
            current.set(
                    storeBoard(
                            "second",
                            stories,
                            List.of(issue("AA1", "Review"), issue("AB1", "Ready"))));
            changes.saved();
            current.set(
                    storeBoard(
                            "third",
                            stories,
                            List.of(issue("AA1", "Review"), issue("AB1", "Review"))));
            changes.saved();
            final Changes.Frame newest = reader.nextFrame(Duration.ZERO).orElseThrow();
            stream.send(events, answer(newest.board()));
            assertThat(events.frames).as("one whole board and one delta").hasSize(2);
            assertThat(events.data(1).path("stories").size())
                    .as("both skipped story changes")
                    .isEqualTo(2);
            assertThat(events.data(1).path("frame").asLong())
                    .as("no gap for a skipped frame")
                    .isEqualTo(1);
            assertThat(events.data(1).path("after").asLong()).as("the last sent frame").isZero();
            assertThat(apply(events.data(0), events.data(1)))
                    .as("all skipped changes recovered")
                    .isEqualTo(AnswerMvc.tree(answer(current.get())));
        }
    }

    /** Warned duplicate ids retain every row through updates. */
    @Test
    void duplicateIdsKeepEveryRowWhenTheyAppearChangeReorderAndClear() throws IOException {
        // Harm: id-keyed replacement hides warned rows with duplicate ids.
        final Board first =
                answer(storeBoard("first", List.of(story("ST1")), List.of(issue("AA1", "Ready"))));
        final List<Warning> warnings = List.of(Warning.idTwice());
        final Story oneStory = story("ST1").withWarnings(warnings);
        final Story otherStory =
                new Story("ST1", "Another row", "Ready", "High", null, List.of(), "", null, true)
                        .withWarnings(warnings);
        final Issue oneIssue = issue("AA1", "Ready").withWarnings(warnings);
        final Issue otherIssue =
                new Issue(
                                "AA1",
                                "porelo-store",
                                "Another issue row",
                                "Ready",
                                "S",
                                List.of(),
                                null,
                                null,
                                "")
                        .withWarnings(warnings);
        final Board second =
                answer(
                        storeBoard(
                                "second",
                                List.of(oneStory, otherStory),
                                List.of(oneIssue, otherIssue)));
        final CapturingEmitter appeared = changes(first, second);
        assertThat(appeared.data(1).path("stories").size())
                .as("both story rows supplied")
                .isEqualTo(2);
        assertThat(appeared.data(1).path("noStory").size())
                .as("both issue rows supplied")
                .isEqualTo(2);
        assertThat(apply(appeared.data(0), appeared.data(1)))
                .as("duplicates appearing applied")
                .isEqualTo(AnswerMvc.tree(second));
        final Board third =
                answer(
                        storeBoard(
                                "third",
                                List.of(otherStory, oneStory),
                                List.of(otherIssue, oneIssue)));
        final CapturingEmitter order = changes(second, third);
        assertThat(apply(order.data(0), order.data(1)))
                .as("duplicate rows reordered without loss")
                .isEqualTo(AnswerMvc.tree(third));
        final CapturingEmitter cleared = changes(third, first);
        assertThat(apply(cleared.data(0), cleared.data(1)))
                .as("a collision clearing keeps its remaining row")
                .isEqualTo(AnswerMvc.tree(first));
    }

    /** Whole replacement members distinguish clearing from retaining. */
    @Test
    void topLevelChangesIncludeEmptyListsAndFalseAndOmitUnchangedMembers() throws IOException {
        // Harm: cleared warnings, pending saves or work counts stay visible because absence means
        // retain.
        final ObjectNode full = (ObjectNode) AnswerMvc.tree(SerializationCheck.sample(Board.class));
        final ObjectNode cleared = full.deepCopy();
        cleared.put("revision", "next");
        for (final String field :
                List.of(
                        "states",
                        "phases",
                        "faults",
                        "repositories",
                        "priorities",
                        "repositoryWarnings",
                        "unlisted",
                        "rules",
                        "pendingSaves")) {
            cleared.set(field, JSON.createArrayNode());
        }
        cleared.put("reasons", false);
        ((ObjectNode) cleared.get("tracker")).put("kind", "local");
        final Board before = board(full);
        final Board after = board(cleared);
        final CapturingEmitter events = changes(before, after);
        for (final String field :
                List.of(
                        "states",
                        "phases",
                        "faults",
                        "repositories",
                        "priorities",
                        "repositoryWarnings",
                        "unlisted",
                        "rules",
                        "pendingSaves")) {
            assertThat(events.data(1).has(field)).as("%s clearing is present", field).isTrue();
            assertThat(events.data(1).path(field).isEmpty()).as("%s clears", field).isTrue();
        }
        assertThat(events.data(1).path("reasons").asBoolean()).as("false replaces true").isFalse();
        assertThat(apply(events.data(0), events.data(1)))
                .as("all top-level replacements applied")
                .isEqualTo(AnswerMvc.tree(after));
    }

    // Harm: the window goes on offering files the tracker no longer takes, or offers none though it
    // takes them now, since no part of a change can tell either.
    @Test
    void aChangeOfWhatTheTrackerTakesAsFilesSendsTheBoardWhole() throws IOException {
        final Board none = answer(oneIssue("r1", "Ready"));
        final ObjectNode takes = (ObjectNode) AnswerMvc.tree(none);
        takes.set(
                "attachments",
                AnswerMvc.tree(
                        SerializationCheck.sample(
                                org.fuin.porelo.contracts.planner.AttachmentLimits.class)));
        final Board some = board(takes);

        final CapturingEmitter events = new CapturingEmitter();
        final BoardChanges stream = new BoardChanges();
        stream.send(events, none);
        stream.send(events, some);
        stream.send(events, none);

        assertThat(events.frames)
                .as("each a whole board")
                .hasSize(3)
                .allMatch(frame -> frame.startsWith("event:board\n"));
        assertThat(events.data(1)).as("with the files taken").isEqualTo(AnswerMvc.tree(some));
        assertThat(events.data(2)).as("and without").isEqualTo(AnswerMvc.tree(none));
    }

    @Test
    void theTrackersPrioritiesAreAnsweredAndTheirChangeAloneIsSent() throws IOException {
        // Harm: the window offers a priority the tracker has none for, or keeps offering it after
        // the tracker lost it.
        final org.fuin.porelo.planner.store.Board board = oneIssue("r1", "Ready");
        final Board before = answer(board);
        final Board after =
                answer(
                        new org.fuin.porelo.planner.store.Board(
                                board.revision(),
                                board.workflow(),
                                board.stories(),
                                board.issues(),
                                board.repositories(),
                                board.faults(),
                                board.tracked(),
                                board.unlisted(),
                                board.repositoryWarnings(),
                                org.fuin.porelo.planner.store.Takes.ALL.withPriorities(
                                        List.of("High", "Low"))));

        final CapturingEmitter events = changes(before, after);

        assertThat(events.data(0).path("priorities").toString())
                .isEqualTo("[\"Highest\",\"High\",\"Medium\",\"Low\",\"Lowest\"]");
        assertThat(events.data(1).path("priorities").toString()).isEqualTo("[\"High\",\"Low\"]");
    }

    private static org.fuin.porelo.planner.store.Board storeBoard(
            final String revision, final List<Story> stories, final List<Issue> issues) {
        return new org.fuin.porelo.planner.store.Board(
                new Revision(revision),
                new Workflow(List.of("Ready", "Review", "Done"), List.of(), List.of("Done"))
                        .marked(List.of(), "Review"),
                stories,
                issues);
    }

    private static org.fuin.porelo.planner.store.Board oneIssue(
            final String revision, final String state) {
        return storeBoard(revision, List.of(story("ST1", "AA1")), List.of(issue("AA1", state)));
    }

    private static Story story(final String id, final String... issues) {
        return new Story(id, "Story " + id, "Ready", "High", null, List.of(issues), "", null, true);
    }

    private static Issue issue(final String id, final String state) {
        return new Issue(
                id,
                "porelo-store",
                "Issue " + id,
                state,
                "S",
                List.of(),
                null,
                null,
                "",
                Worker.AGENT,
                Risk.ORDINARY,
                null,
                null,
                null,
                List.of(),
                List.of());
    }

    private static Board answer(final org.fuin.porelo.planner.store.Board board) {
        return BoardController.boardOf(
                board,
                false,
                Tracker.adapter("github", "GitHub"),
                new BoardAnswers.Freshness(java.time.Instant.parse("2026-12-09T09:00:00Z"), null));
    }

    private static PlanningStore store(
            final AtomicReference<org.fuin.porelo.planner.store.Board> current) {
        return new PlanningStore() {
            /** Answers the board held by this in-memory store. */
            @Override
            public org.fuin.porelo.planner.store.Board board() {
                return current.get();
            }

            /** Keeps the current board on refresh. */
            @Override
            public org.fuin.porelo.planner.store.Board refresh() {
                return board();
            }
        };
    }

    private static CapturingEmitter changes(final Board before, final Board after)
            throws IOException {
        final CapturingEmitter events = new CapturingEmitter();
        final BoardChanges stream = new BoardChanges();
        stream.send(events, before);
        stream.send(events, after);
        return events;
    }

    /** Applies the wire contract independently of the producer, including repeated ids. */
    private static JsonNode apply(final JsonNode before, final JsonNode delta) {
        final ObjectNode board = ((ObjectNode) before).deepCopy();
        board.set("stories", collection(before, delta, "stories", "removedStories", "storyOrder"));
        board.set("noStory", collection(before, delta, "noStory", "removedIssues", "noStoryOrder"));
        final Set<String> patch =
                Set.of(
                        "frame",
                        "after",
                        "before",
                        "stories",
                        "removedStories",
                        "noStory",
                        "removedIssues",
                        "storyOrder",
                        "noStoryOrder");
        delta.properties()
                .forEach(
                        field -> {
                            if (!patch.contains(field.getKey())) {
                                board.set(field.getKey(), field.getValue());
                            }
                        });
        return board;
    }

    private static ArrayNode collection(
            final JsonNode before,
            final JsonNode delta,
            final String member,
            final String removed,
            final String order) {
        final Map<String, ArrayDeque<JsonNode>> rows = new HashMap<>();
        final List<String> ids = new ArrayList<>();
        before.path(member)
                .forEach(
                        row -> {
                            final String id = row.path("id").asString();
                            ids.add(id);
                            rows.computeIfAbsent(id, key -> new ArrayDeque<>()).add(row);
                        });
        delta.path(removed).forEach(id -> rows.remove(id.asString()));
        delta.path(member).forEach(row -> rows.remove(row.path("id").asString()));
        delta.path(member)
                .forEach(
                        row ->
                                rows.computeIfAbsent(
                                                row.path("id").asString(),
                                                key -> new ArrayDeque<>())
                                        .add(row));
        if (delta.has(order)) {
            ids.clear();
            delta.path(order).forEach(id -> ids.add(id.asString()));
        }
        final ArrayNode result = JSON.createArrayNode();
        for (final String id : ids) {
            result.add(rows.get(id).removeFirst());
        }
        return result;
    }

    /** Captures exactly the SSE fields and the JSON body that the HTTP emitter sends. */
    private static final class CapturingEmitter extends SseEmitter {
        private final List<String> frames = new ArrayList<>();

        /** Writes the event fields and serializes its JSON data for wire assertions. */
        @Override
        public void send(final SseEventBuilder event) throws IOException {
            final StringBuilder wire = new StringBuilder();
            for (final DataWithMediaType item : event.build()) {
                wire.append(
                        item.getData() instanceof String text
                                ? text
                                : AnswerJson.write(item.getData()));
            }
            frames.add(wire.toString());
        }

        private JsonNode data(final int index) {
            final String wire = frames.get(index);
            return JSON.readTree(wire.substring(wire.indexOf("data:") + 5).strip());
        }
    }

    /** A project's real store with the registry that follows it, closed with the test. */
    record Followed(Projects projects, ChangesRegistry changes) implements AutoCloseable {

        static Followed of(final FixtureProject project) {
            final Projects projects =
                    TestProjects.fromGit(StoreConfiguration.gitProjects(project.environment()));
            return new Followed(
                    projects,
                    new ChangesRegistry(
                            projects.tracker(),
                            Duration.ofHours(1),
                            Executors.newSingleThreadScheduledExecutor()));
        }

        @Override
        public void close() {
            changes.close();
        }
    }

    private static MockMvc mvc(
            final FixtureProject project, final Projects projects, final ChangesRegistry changes)
            throws Exception {
        final MockMvc mvc =
                MockMvcBuilders.standaloneSetup(
                                new BoardController(projects.tracker(), changes),
                                new EventsController(
                                        projects, changes, Duration.ofSeconds(2), new TaskHelds()))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
        GivenInTests.give(projects, "alpha", project.source());
        return mvc;
    }

    @Test
    void anEventIsReadOnlyOnceItsBlankLineCame() throws Exception {
        // Harm: the stream is read while an event is being written, and a test that waits for it
        // fails now and then on half of it, which stops a Build that has no fault.
        final MockHttpServletResponse events = new MockHttpServletResponse();
        events.getWriter().write("event:work\nid:r1\ndata:{\"stories\":[]}\n\n");
        events.getWriter().write("event:work\nid:r2\ndata:{\"stories\":[");
        events.getWriter().flush();
        assertThat(works(events)).as("the work whose blank line came").hasSize(1);

        events.getWriter().write("]}\n\n");
        events.getWriter().flush();
        assertThat(works(events)).as("both works, once the second ended").hasSize(2);
    }

    /** The data of each event work, in order. */
    private static List<JsonNode> works(final MockHttpServletResponse events) {
        final List<JsonNode> works = new ArrayList<>();
        for (final String event : content(events).split("\n\n")) {
            if (event.contains("event:work\n") && event.contains("data:")) {
                works.add(JSON.readTree(event.substring(event.indexOf("data:") + 5)));
            }
        }
        return works;
    }

    private static int boards(final MockHttpServletResponse events) {
        final Matcher matcher = BOARD.matcher(content(events));
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static String lastRevision(final MockHttpServletResponse events) {
        final Matcher matcher = BOARD.matcher(content(events));
        String last = null;
        while (matcher.find()) {
            last = matcher.group(1);
        }
        assertThat(last).as("a board's revision").isNotNull();
        return last;
    }

    private static String content(final MockHttpServletResponse events) {
        return WholeEvents.of(events);
    }

    private static void within(
            final BooleanSupplier condition,
            final String what,
            final MockHttpServletResponse events)
            throws InterruptedException {
        final long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() < end)
                    .as("%s within 20 s; the stream so far:%n%s", what, content(events))
                    .isTrue();
            Thread.sleep(50);
        }
    }

    /** A board of an answer's JSON, read as the contract reads it. */
    private static Board board(final JsonNode tree) {
        return Board.read(org.fuin.porelo.contracts.base.Json.parse(tree.toString())).orThrow();
    }
}
