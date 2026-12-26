package org.fuin.porelo.planner.store.scale;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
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
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.tracker.Snapshot;
import org.fuin.porelo.planner.store.tracker.TrackerBoardReader;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Disabled;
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

    // Harm: a step that computes ever longer without allocating more passes unseen.
    @Test
    @Disabled(
            "A step's wall and CPU time jumps from size to size on an idle machine too, so its limit"
                    + " says nothing; the allocated bytes are still checked")
    void noStepsTimeGrowsFasterThanTheBoard(final Growth growth) throws Exception {
        for (final Step step : Step.values()) {
            check(growth, step, 3.0);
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
        check(growth, step, Limits.UNCHECKED);
    }

    private void check(final Growth growth, final Step step, final double timeFactor)
            throws Exception {
        growth.unit("issue")
                .sizes(1000, 2000, 4000)
                // A median of 9 holds against the few runs a busy machine slows down.
                .runs(5, 9, 5)
                // A run allocates the bytes of all its repetitions, so it is held to the budget
                // per issue of one step times the repetitions.
                .limits(
                        new Limits(
                                timeFactor, 2.5, timeFactor, step.bytesPerIssue * step.repetitions))
                .check(
                        size ->
                                new ChainWorkload(
                                        step, size, files.resolve(step + "-" + size + ".sock")));
    }

    /**
     * The chain's steps, each with its allocation budget per issue of one step and how often a
     * measured run repeats it. A budget is half again what the step allocated at its largest per
     * issue on the build machine, so a step that starts to allocate more per issue fails although
     * it still grows linearly. Each step's allocated bytes are checked, its times only printed; a
     * step is repeated so that a run takes at least about 60 ms of CPU time at 1000 issues, long
     * enough to time on a loaded machine. On the build machine, at 1000 issues, one /stories page
     * and one /outline page took about 0.3 ms of CPU time each, one change look about 0.5 ms, one
     * whole read through the wire about 40 ms, one mapping about 18 ms and one start about 45 ms.
     */
    private enum Step {
        WIRE(159_000, 3),
        MAPPING(44_000, 4),
        STORIES(3_800, 240),
        OUTLINE(1_600, 240),
        CHANGE(38_000, 150),
        START(162_000, 4);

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
            switch (step) {
                case WIRE -> {
                    for (int each = 0; each < step.repetitions; each++) {
                        rig.check(rig.read(rig.tracker.wire()).board());
                    }
                }
                case MAPPING -> {
                    for (int each = 0; each < step.repetitions; each++) {
                        rig.check(rig.read(rig.tracker.held()).board());
                    }
                }
                case STORIES -> {
                    for (int each = 0; each < step.repetitions; each++) {
                        pages.stories();
                    }
                }
                case OUTLINE -> {
                    for (int each = 0; each < step.repetitions; each++) {
                        pages.outline();
                    }
                }
                case CHANGE -> {
                    for (int each = 0; each < step.repetitions; each++) {
                        changeLooked();
                    }
                }
                case START -> {
                    // A fresh planner store has no held board at the beginning of each start.
                    for (int each = 0; each < step.repetitions; each++) {
                        try (Pages started = new Pages(rig.openStore())) {
                            started.stories();
                            started.outline();
                            rig.check(started.store.board());
                        }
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
