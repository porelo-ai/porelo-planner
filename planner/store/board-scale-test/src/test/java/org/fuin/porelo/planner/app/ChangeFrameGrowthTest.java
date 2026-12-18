package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import org.fuin.porelo.acceptance.growth.Growth;
import org.fuin.porelo.acceptance.growth.GrowthExtension;
import org.fuin.porelo.acceptance.growth.Limits;
import org.fuin.porelo.acceptance.growth.Workload;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ItemList;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/**
 * The events stream's {@code change} frame for one changed item and the {@code work} frame beside
 * it, from the store's changed board to the frames' bytes, at the sizes a real board grows to.
 */
@Isolated
@ExtendWith(GrowthExtension.class)
class ChangeFrameGrowthTest {

    private static final String PROJECT = "generated";

    private static final String REPOSITORY = "repo-01";

    private static final List<String> STATES = List.of("Idea", "Backlog", "Finished");

    private static final Workflow WORKFLOW =
            new Workflow(STATES, List.of(new Workflow.Phase("All", STATES)), List.of("Finished"))
                    .marked(List.of("Backlog"), null);

    /** Every story holds this many issues. */
    private static final int PER_STORY = 9;

    @Test
    void oneChangedItemsFrameGrowsWithTheChangeNotTheBoard(final Growth growth) throws Exception {
        // Harm: the window's stream builds the change of one moved issue from the whole board, so
        // every move on a board of thousands of issues costs the planner as much as sending the
        // board whole, and it falls behind the person's moves as the board grows.
        growth.unit("issue")
                .sizes(1000, 2000, 4000)
                // A frame takes a few milliseconds, too short to time on a loaded machine; its
                // bytes hold to the byte, and a frame built from the whole board doubles them.
                .limits(new Limits(Limits.UNCHECKED, 1.3, Limits.UNCHECKED, 0))
                .check(FrameWorkload::new);
    }

    /** One issue of the board, in a story or none. */
    private static Issue issue(final int number, final String state, final String parent) {
        return new Issue(
                REPOSITORY + "#" + number,
                REPOSITORY,
                "Issue " + number,
                state,
                "M",
                List.of(),
                parent,
                null,
                "## What must be true\n\nThe board keeps its work.\n");
    }

    /** A board of the size given, in stories of nine issues each. */
    private static Board board(final int size) {
        final int stories = size / (PER_STORY + 1);
        final List<Story> all = new ArrayList<>();
        final List<Issue> issues = new ArrayList<>();
        int number = stories;
        for (int at = 1; at <= stories; at++) {
            final String story = REPOSITORY + "#" + at;
            final List<String> children = new ArrayList<>();
            for (int child = 0; child < PER_STORY; child++) {
                number++;
                children.add(REPOSITORY + "#" + number);
                issues.add(issue(number, "Idea", story));
            }
            all.add(new Story(story, "Story " + at, "Idea", "High", null, children, "", null));
        }
        return new Board(new Revision("r-0"), WORKFLOW, all, issues, new Work(Map.of(), List.of()));
    }

    /**
     * The board laid with the issue in the middle moved to the other of its two states, as the
     * tracker store lays a change: the issue set into the issue list before, which shares all but
     * one path with the new list, and the board's other parts kept as they are.
     */
    private static Board laid(final Board before, final int revision) {
        if (!(before.issues() instanceof ItemList<Issue> issues)) {
            throw new IllegalStateException("A board holds its issues as an item list");
        }
        final int middle = issues.size() / 2;
        final Issue was = issues.get(middle);
        final Issue moved = was.withState(was.state().equals("Idea") ? "Backlog" : "Idea");
        return new Board(
                new Revision("r-" + revision),
                before.workflow(),
                before.stories(),
                issues.with(middle, moved),
                before.work(),
                before.repositories(),
                before.faults(),
                before.owner(),
                before.unlisted(),
                before.repositoryWarnings());
    }

    /** A stream's emitter that writes each event's text and data as the window's stream would. */
    private static final class Counted extends SseEmitter {

        private final JsonMapper json = JsonMapper.builder().build();

        /** The bytes of the last event sent. */
        long bytes;

        /** The text of the last event sent, without its data. */
        String named = "";

        Counted() {
            super(0L);
        }

        /** Spring 7 writes an event's parts without its set-taking send: each event comes here. */
        @Override
        public void send(final SseEventBuilder event) throws IOException {
            send(event.build());
        }

        @Override
        public void send(final Set<DataWithMediaType> items) throws IOException {
            long sent = 0;
            final StringBuilder text = new StringBuilder();
            for (final DataWithMediaType item : items) {
                if (item.getData() instanceof String line) {
                    text.append(line);
                    sent += line.getBytes(StandardCharsets.UTF_8).length;
                } else {
                    sent += json.writeValueAsBytes(item.getData()).length;
                }
            }
            bytes = sent;
            named = text.toString();
        }
    }

    /**
     * A project followed by one window, its store's board laid anew with one issue moved on each
     * run, each a new issue list as the tracker store lays it: each run serves the change through
     * the registry's poll, maps the frame to the window's board and sends it as the stream does.
     */
    private static final class FrameWorkload implements Workload, AutoCloseable {

        private volatile Board current;
        private int revision;
        private final ChangesRegistry changes;
        private final Projects projects;
        private final Changes.Subscription subscription;
        private final WorkService.Follow follow;
        private final BoardChanges sent = new BoardChanges();
        private final WorkFrames works = new WorkFrames();
        private final Counted emitter = new Counted();
        private long firstBytes;

        FrameWorkload(final int size) throws IOException {
            current = board(size);
            final PlanningStore store =
                    new PlanningStore() {
                        @Override
                        public Board board() {
                            return current;
                        }

                        @Override
                        public Board refresh() {
                            return current;
                        }
                    };
            projects = new Projects((project, repository, branch) -> store);
            projects.put(PROJECT, "https://example.org/fake-org/repo-01.git", null);
            changes =
                    new ChangesRegistry(
                            projects,
                            Duration.ofHours(1),
                            Executors.newSingleThreadScheduledExecutor());
            subscription = changes.subscribe(PROJECT);
            follow = new WorkService(changes, new TaskHelds()).follow(PROJECT);
            // The whole first board is outside the measured runs, as on a stream's first event.
            final Changes.Frame first = subscription.firstFrame();
            final FrameAnswers.Answer answer = follow.board(first);
            assertThat(sent.send(emitter, answer)).as("the first board sent").isTrue();
            assertThat(emitter.named).as("the first event").startsWith("event:board");
            firstBytes = emitter.bytes;
            assertThat(works.send(emitter, follow.work(first, answer.working())))
                    .as("the first work sent")
                    .isTrue();
        }

        @Override
        public void run() throws Exception {
            final Board before = current;
            current = laid(before, ++revision);
            assertThat(current.issues())
                    .as("the issues laid anew, a list of their own")
                    .isNotSameAs(before.issues());
            changes.refresh(PROJECT);
            final Changes.Frame frame =
                    subscription.nextFrame(Duration.ofSeconds(10)).orElseThrow();
            final FrameAnswers.Answer answer = follow.board(frame);
            assertThat(sent.send(emitter, answer)).as("the change sent").isTrue();
            assertThat(emitter.named).as("the event sent").startsWith("event:change");
            assertThat(emitter.bytes)
                    .as("the change's bytes against the whole board's %d", firstBytes)
                    .isLessThan(firstBytes / 10);
            // The moved issue enters or leaves a working state, so its work changes with it.
            assertThat(works.send(emitter, follow.work(frame, answer.working())))
                    .as("the work sent")
                    .isTrue();
            assertThat(emitter.named).as("the event beside it").startsWith("event:work");
            assertThat(emitter.bytes).as("the work's bytes, one issue's alone").isLessThan(1000);
        }

        @Override
        public void close() {
            try {
                subscription.close();
                changes.close();
            } finally {
                projects.forgetAll();
            }
        }
    }
}
