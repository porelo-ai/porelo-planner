package org.fuin.porelo.planner.store.scale;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.fuin.porelo.acceptance.growth.Growth;
import org.fuin.porelo.acceptance.growth.GrowthExtension;
import org.fuin.porelo.acceptance.growth.Limits;
import org.fuin.porelo.acceptance.growth.Point;
import org.fuin.porelo.acceptance.growth.Workload;
import org.fuin.porelo.contracts.planner.Outline;
import org.fuin.porelo.contracts.planner.StoryList;
import org.fuin.porelo.issues.api.InstalledIssueTrackers;
import org.fuin.porelo.planner.app.AgentReadsController;
import org.fuin.porelo.planner.app.BoardController;
import org.fuin.porelo.planner.app.ChangesRegistry;
import org.fuin.porelo.planner.app.Projects;
import org.fuin.porelo.planner.app.ScaleProjects;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.tracker.BoardModel;
import org.fuin.porelo.planner.store.tracker.Snapshot;
import org.fuin.porelo.planner.store.tracker.TrackerBoardReader;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Guards against board growth exhausting memory or making the planning window wait quadratically.
 */
@Isolated
@ExtendWith(GrowthExtension.class)
class BoardChainGrowthTest {

    /**
     * Names the executable launcher of an installed GitHub adapter; without it the adapter start is
     * skipped.
     */
    static final String ADAPTER = "planner.chain.adapter";

    /** Names the cache directory the adapter is given as {@code XDG_CACHE_HOME}. */
    static final String CACHE = "planner.chain.cache";

    /** Names the board the adapter serves from that cache. */
    static final String BOARD = "planner.chain.board";

    /** The planner's own board, the one the measurement below was taken on. */
    static final String OWN_BOARD = "https://github.com/orgs/porelo-ai/projects/1";

    /*
     * The wall time budget of one planner start through the installed adapter: the adapter
     * started, the whole board read through WholeBoard and mapped, and the first /stories page
     * answered. On the build machine, the native GitHub adapter answering from the operator's
     * cache of 1875 issues took 3382 ms of wall time per start; the budget is 1.5 times that.
     */
    static final long START_NANOS = Duration.ofMillis(5073).toNanos();

    /*
     * The allocation budget of one start in the planner: 1.5 times the about 340 MB a start
     * through a JVM-run GitHub adapter allocated on the planner's own board of 2172 issues; what
     * the planner allocates does not depend on how the adapter runs.
     */

    static final long START_BYTES = 510L * 1024 * 1024;

    /** The items as each part of the chain holds them, whose methods are counted. */
    private static final String ITEMS =
            Stream.of(
                            org.fuin.porelo.contracts.adapter.issues.Issue.class,
                            org.fuin.porelo.issues.api.model.Issue.class,
                            BoardModel.ProjectItem.class,
                            BoardModel.BoardIssue.class,
                            ItemView.class,
                            Issue.class,
                            Story.class,
                            AgentReads.OutlineIssue.class,
                            AgentReads.OutlineStory.class)
                    .map(Class::getName)
                    .collect(Collectors.joining(";"));

    @TempDir Path files;

    @Test
    void aWholeReadThroughTheWireGrowsLinearly(final Growth growth) throws Exception {
        check(growth, Step.WIRE);
    }

    @Test
    void mappingDecodedAnswersGrowsLinearly(final Growth growth) throws Exception {
        check(growth, Step.MAPPING);
    }

    @Test
    void aStoriesPageGrowsLinearly(final Growth growth) throws Exception {
        check(growth, Step.STORIES);
    }

    @Test
    void anOutlinePageGrowsLinearly(final Growth growth) throws Exception {
        check(growth, Step.OUTLINE);
    }

    @Test
    void oneChangedItemGrowsLinearly(final Growth growth) throws Exception {
        check(growth, Step.CHANGE);
    }

    @Test
    void aPlannerOpeningThroughItsFirstPagesGrowsLinearly(final Growth growth) throws Exception {
        check(growth, Step.START);
    }

    @Test
    void everyStepReadsTheItemsAsOftenAsTheBoardGrows() throws Exception {
        // Harm: a step that looks through the whole board for each of its issues makes a person
        // with a large board wait ever longer, though it allocates nothing more.
        final List<String> broken = new ArrayList<>();
        for (final Step step : Step.values()) {
            final long small = reads(step, 1000);
            final long large = reads(step, 4000);
            System.out.printf(
                    "Reads of items by %s: %d at 1000 issues, %d at 4000%n", step, small, large);
            // A linear step reads 4 times as often, a quadratic one 16 times.
            if (small == 0 || large < small || large > 5 * small) {
                broken.add(step + " read " + small + " times, then " + large);
            }
        }
        assertThat(broken)
                .as(
                        "the steps that read no items, fewer of a larger board, or over 5 times as many")
                .isEmpty();
    }

    /**
     * How often one run of a step calls a method of an item, as JFR counts it: the same on every
     * machine. A scan over what a step took out of the items, such as their ids, is not seen.
     */
    private long reads(final Step step, final int size) throws Exception {
        try (ChainWorkload workload =
                new ChainWorkload(step, size, files.resolve(step + "-reads-" + size + ".sock"))) {
            // What only a first run does is not counted.
            workload.once();
            final Path counted = files.resolve(step + "-reads-" + size + ".jfr");
            try (Recording recording = new Recording()) {
                recording
                        .enable("jdk.MethodTiming")
                        .with("filter", ITEMS)
                        .with("period", "endChunk");
                recording.start();
                workload.once();
                recording.stop();
                recording.dump(counted);
            }
            return RecordingFile.readAllEvents(counted).stream()
                    .filter(event -> event.getEventType().getName().equals("jdk.MethodTiming"))
                    .mapToLong(event -> event.getLong("invocations"))
                    .sum();
        }
    }

    /*
     * Measures starts, not board growth: every start reads the same board, so the step checks a
     * budget per start. The board's growth through an installed adapter is measured by an
     * end-to-end fixture of its own.
     */
    @Test
    void eachPlannerStartThroughAnInstalledAdapterStaysWithinTheStartBudget(final Growth growth)
            throws Exception {
        // Harm: a planner started through the installed adapter keeps the person waiting for the
        // first board well past what a start took on the build machine, or answers it from an
        // empty or broken board.
        final String launcher = System.getProperty(ADAPTER, "");
        Assumptions.assumeFalse(
                launcher.isBlank(),
                "Skipped: the system property "
                        + ADAPTER
                        + " names no adapter launcher, so no start through an installed adapter is measured");
        final Path executable = Path.of(launcher);
        assertThat(Files.isRegularFile(executable) && Files.isExecutable(executable))
                .as("%s names an executable file: %s", ADAPTER, executable)
                .isTrue();
        final String cache = System.getProperty(CACHE, "");
        assertThat(cache)
                .as("%s names the adapter's cache directory beside %s", CACHE, ADAPTER)
                .isNotBlank();
        assertThat(Path.of(cache)).as("the adapter's cache directory").isDirectory();
        final AdapterStart start =
                AdapterStart.prepared(
                        executable,
                        Path.of(cache),
                        System.getProperty(BOARD, OWN_BOARD),
                        files.resolve("adapter"));
        // A run at a size of n is n starts, each through a fresh adapter process.
        final List<Point> points =
                growth.unit("start")
                        .sizes(1, 2)
                        .runs(1, 3, 1)
                        .limits(new Limits(3.0, 2.5, 3.0, START_BYTES))
                        .check(
                                starts ->
                                        () -> {
                                            for (int each = 0; each < starts; each++) {
                                                startedOnce(start);
                                            }
                                        });
        for (final Point point : points) {
            assertThat(point.wallNanos() / point.size())
                    .as("wall time of one start at %d starts, in nanoseconds", point.size())
                    .isLessThanOrEqualTo(START_NANOS);
        }
    }

    /** A planner start through the adapter until its first /stories page is answered. */
    private static void startedOnce(final AdapterStart start) throws Exception {
        try (InstalledIssueTrackers trackers = start.started();
                Pages pages = new Pages(start.store(trackers))) {
            pages.answered();
        }
    }

    private void check(final Growth growth, final Step step) throws Exception {
        growth.unit("issue")
                .sizes(1000, 2000, 4000)
                // The bytes are exact, so a few runs say them.
                .runs(5, 3, 1)
                // A run allocates the bytes of all its repetitions, so it is held to the budget
                // per issue of one step times the repetitions.
                .limits(
                        new Limits(
                                Limits.UNCHECKED,
                                2.5,
                                Limits.UNCHECKED,
                                step.bytesPerIssue * step.repetitions))
                .check(
                        size ->
                                new ChainWorkload(
                                        step, size, files.resolve(step + "-" + size + ".sock")));
    }

    /**
     * The chain's steps, each with its allocation budget per issue of one step and how often a
     * measured run repeats it. A budget is half again what the step allocated at its largest per
     * issue on the build machine, so a step that starts to allocate more per issue fails although
     * it still grows linearly. Each step's allocated bytes are checked, its times only printed,
     * since they jump from size to size on an idle machine too; a step that allocates little is
     * repeated, so that what the JVM allocates beside it weighs little.
     */
    private enum Step {
        WIRE(159_000, 1),
        MAPPING(44_000, 1),
        STORIES(3_800, 40),
        OUTLINE(1_600, 40),
        CHANGE(38_000, 20),
        START(162_000, 1);

        private final long bytesPerIssue;

        private final int repetitions;

        Step(final long bytesPerIssue, final int repetitions) {
            this.bytesPerIssue = bytesPerIssue;
            this.repetitions = repetitions;
        }
    }

    private static final class ChainWorkload implements Workload, AutoCloseable {

        private final Step step;
        private final ScaleRig rig;
        private final Pages pages;
        private final TrackerBoardReader changing;

        ChainWorkload(final Step step, final int size, final Path socket) throws Exception {
            this.step = step;
            this.rig = new ScaleRig(size, socket);
            this.changing = rig.reader(rig.tracker.wire());
            // The held board and service wiring are outside the measured page reads.
            this.pages = new Pages(rig.openStore());
            rig.check(pages.store.board());
        }

        @Override
        public void run() throws Exception {
            for (int each = 0; each < step.repetitions; each++) {
                once();
            }
        }

        void once() throws Exception {
            switch (step) {
                case WIRE -> rig.check(rig.read(rig.tracker.wire()).board());
                case MAPPING -> rig.check(rig.read(rig.tracker.held()).board());
                case STORIES -> pages.stories();
                case OUTLINE -> pages.outline();
                case CHANGE -> changeLooked();
                case START -> {
                    // A fresh planner store has no held board at the beginning of each start.
                    try (Pages started = new Pages(rig.openStore())) {
                        started.stories();
                        started.outline();
                        rig.check(started.store.board());
                    }
                }
            }
        }

        /** One change look laying one edited issue onto the held board. */
        private void changeLooked() throws Exception {
            final int before = rig.tracker.changes();
            // Reuse the unchanged input so every repetition lays on the same real edit.
            final Snapshot changed = changing.probe().look(rig.held);
            assertThat(changed).as("the change look returns a board").isNotNull();
            rig.check(changed.board());
            assertThat(changed.board().issue(rig.changedId()).orElseThrow().title())
                    .as("the changed wire issue reaches the planner's board")
                    .isEqualTo("Changed issue");
            assertThat(changed.tokens().board())
                    .as("the changed board carries its new token")
                    .isEqualTo("changed");
            assertThat(rig.tracker.since())
                    .as("the look uses the held board's token")
                    .isEqualTo("held");
            assertThat(rig.tracker.changes())
                    .as("one change look is made per repetition")
                    .isEqualTo(before + 1);
        }

        @Override
        public void close() throws Exception {
            try {
                pages.close();
            } finally {
                rig.close();
            }
        }
    }

    private static final class Pages implements AutoCloseable {

        private static final String PROJECT = "generated";
        private final PlanningStore store;
        private final Projects projects;
        private final ChangesRegistry changes;
        private final BoardController board;
        private final AgentReadsController agents;

        Pages(final PlanningStore store) {
            this.store = store;
            this.projects = ScaleProjects.of(store);
            projects.put(PROJECT, "https://example.org/fake-org/repo-01.git", null);
            this.changes =
                    new ChangesRegistry(
                            projects.tracker(),
                            Duration.ofSeconds(30),
                            Executors.newSingleThreadScheduledExecutor());
            this.board = new BoardController(projects.tracker(), changes);
            this.agents = new AgentReadsController(projects.tracker());
        }

        private static MockHttpServletRequest page() {
            final MockHttpServletRequest request = new MockHttpServletRequest();
            request.setParameter("limit", "200");
            return request;
        }

        void stories() {
            final StoryList answer = board.stories(PROJECT, page());
            assertThat(answer.stories())
                    .as("the actual stories page contains generated stories")
                    .isNotEmpty()
                    .hasSizeLessThanOrEqualTo(200);
            assertThat(answer.revision())
                    .as("the page belongs to the held board")
                    .isEqualTo(store.board().revision().value());
        }

        /**
         * The first /stories page of a board whose stories the test does not know, answered from a
         * board with at least one issue and no fault, so an empty or broken cache fails.
         */
        void answered() {
            final StoryList answer = board.stories(PROJECT, page());
            final Board held = store.board();
            assertThat(answer.revision())
                    .as("the page belongs to the held board")
                    .isEqualTo(held.revision().value());
            assertThat(held.issues())
                    .as("the issues of the board the page was answered from")
                    .isNotEmpty();
            assertThat(held.faults())
                    .as("the faults of the board the page was answered from")
                    .isEmpty();
        }

        void outline() {
            final Outline answer = agents.getOutline(PROJECT, page());
            assertThat(answer.stories())
                    .as("the actual outline contains generated story rows")
                    .isNotEmpty()
                    .hasSizeLessThanOrEqualTo(200);
            assertThat(answer.revision())
                    .as("the outline belongs to the held board")
                    .isEqualTo(store.board().revision().value());
        }

        @Override
        public void close() {
            try {
                changes.close();
            } finally {
                projects.forgetAll();
            }
        }
    }
}
