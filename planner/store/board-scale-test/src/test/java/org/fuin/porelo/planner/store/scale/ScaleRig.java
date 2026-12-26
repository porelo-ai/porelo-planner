package org.fuin.porelo.planner.store.scale;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.fuin.porelo.issues.api.BoardWireFake;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.model.Capability;
import org.fuin.porelo.issues.api.model.Field;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.model.Schema;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.model.Version;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.tracker.IssuesStoreOpener;
import org.fuin.porelo.planner.store.tracker.ProjectConfig;
import org.fuin.porelo.planner.store.tracker.Snapshot;
import org.fuin.porelo.planner.store.tracker.TrackerBoardReader;

/** A generated board behind a local wire tracker, shared with the opt-in GitHub scale rig. */
final class ScaleRig implements AutoCloseable {

    static final long SEED = 1;
    static final String ORG = "fake-org";
    static final URI FORGE = URI.create("https://example.org");
    static final String BOARD = FORGE + "/orgs/" + ORG + "/projects/1";
    static final List<String> STATES =
            List.of("Idea", "Backlog", "Ready", "Implementing", "Review", "Finished", "Rejected");
    static final Workflow WORKFLOW =
            new Workflow(
                            STATES,
                            List.of(new Workflow.Phase("All", STATES)),
                            List.of("Finished", "Rejected"))
                    .marked(List.of("Implementing"), "Review");

    private static final String REPOSITORY = "repo-01";
    private static final Instant UPDATED = Instant.EPOCH;
    private static final String BODY =
            "## What must be true\n\nThe board keeps its work.\n\n"
                    + "A generated issue has ordinary planning text.\n".repeat(32)
                    + "\n## Check\n\necho marker\n";

    final int size;
    final int stories;
    final BoardWireFake tracker;
    final Snapshot held;
    private final TrackedProject project;
    private final ProjectConfig config;

    ScaleRig(final int size, final Path socket) throws IOException {
        this.size = size;
        this.stories = size / 10;
        this.project =
                new TrackedProject(
                        FORGE,
                        ORG,
                        IssuesStoreOpener.KIND,
                        ProjectRepository.named(List.of(REPOSITORY)),
                        WORKFLOW,
                        "c0ffee0",
                        states -> states.isEmpty() ? null : states.getFirst(),
                        "fake",
                        BOARD);
        this.config =
                new ProjectConfig(
                                FORGE,
                                ORG,
                                "c0ffee0",
                                WORKFLOW,
                                project.repositories(),
                                Map.of(),
                                Map.of())
                        .withOptions(
                                new org.fuin.porelo.planner.store.issues.PriorityOptions(
                                        Map.of(
                                                "Highest", "Urgent", "High", "High", "Medium",
                                                "Medium", "Low", "Low")));
        final List<Issue> issues = new ArrayList<>();
        for (int story = 1; story <= stories; story++) {
            final int first = stories + (story - 1) * 10 + 1;
            issues.add(
                    issue(
                            story,
                            true,
                            0,
                            IntStream.range(first, first + 10).mapToObj(ScaleRig::ref).toList(),
                            false));
        }
        for (int index = 1; index <= size; index++) {
            issues.add(issue(stories + index, false, (index - 1) / 10 + 1, List.of(), false));
        }
        final Schema schema =
                new Schema(
                        STATES,
                        List.of(
                                select(FieldNames.SIZE, "XS", "S", "M", "L", "XL"),
                                select(FieldNames.PRIORITY, "Urgent", "High", "Medium", "Low"),
                                select(FieldNames.RISK, "harm", "ordinary", "small"),
                                select(FieldNames.WORKER, "Agent", "Manual"),
                                number(FieldNames.RANK),
                                number(FieldNames.ESTIMATE),
                                number(FieldNames.MINUTES),
                                number(FieldNames.VM_MINUTES),
                                number(FieldNames.TOKENS),
                                number(FieldNames.STAGES)),
                        List.of("Story", "Issue"),
                        List.of(scope()),
                        // As a GitHub board: stories are their issues' parents.
                        Set.of(Capability.PARENTS, Capability.BLOCKERS),
                        new Schema.Limits(256, 65536, 65536, 100, 50, 100, 50, null),
                        List.of("bug", "documentation"),
                        new org.fuin.porelo.issues.api.model.Priority(
                                new org.fuin.porelo.issues.api.model.FieldName(FieldNames.PRIORITY),
                                "Urgent",
                                "High",
                                "Medium",
                                "Low",
                                null));
        this.tracker =
                new BoardWireFake(
                        socket,
                        BOARD,
                        schema,
                        issues,
                        issue(stories + 1, false, 1, List.of(), true));
        this.held = reader(tracker.held()).read(config);
        check(held.board());
    }

    private static Field select(final String name, final String... options) {
        return new Field(new FieldName(name), Field.Kind.SELECT, List.of(options));
    }

    private static Field number(final String name) {
        return new Field(new FieldName(name), Field.Kind.NUMBER, List.of());
    }

    private static ScopeRef scope() {
        return new ScopeRef(FORGE + "/" + ORG + "/" + REPOSITORY);
    }

    private static IssueRef ref(final int number) {
        return new IssueRef(REPOSITORY + "#" + number);
    }

    private static Issue issue(
            final int number,
            final boolean story,
            final int parent,
            final List<IssueRef> children,
            final boolean changed) {
        return new Issue(
                ref(number),
                REPOSITORY + "#" + String.format("%010d", number),
                "#" + number,
                ORG + "/" + REPOSITORY + "#" + number,
                URI.create(scope().value() + "/issues/" + number),
                scope(),
                new Version(changed ? "changed" : "held"),
                UPDATED,
                UPDATED,
                null,
                changed ? "Changed issue" : (story ? "Story " : "Issue ") + number,
                BODY,
                story ? IssueMapping.STORY_TYPE : "Issue",
                true,
                null,
                null,
                List.of(),
                List.of("planning"),
                parent == 0 ? null : ref(parent),
                children,
                List.of(),
                true,
                false,
                "Backlog",
                STATES,
                Map.of(
                        new FieldName(FieldNames.SIZE),
                        new FieldValue.Option("M"),
                        new FieldName(FieldNames.PRIORITY),
                        new FieldValue.Option("Medium"),
                        new FieldName(FieldNames.RISK),
                        new FieldValue.Option("ordinary"),
                        new FieldName(FieldNames.WORKER),
                        new FieldValue.Option("Agent")),
                Map.of(Issue.COLUMN, UPDATED));
    }

    TrackerBoardReader reader(final IssueTracker through) {
        return new TrackerBoardReader(through, BOARD, StoryStates.following(project::storyStates));
    }

    Snapshot read(final IssueTracker through) {
        return reader(through).read(config);
    }

    PlanningStore openStore() {
        return new IssuesStoreOpener(
                        new TokenHold(origin -> BoardWireFake.MARKER, Duration.ofSeconds(30)),
                        (access, board) -> tracker.wire(),
                        Duration.ofSeconds(30))
                .refreshing(Runnable::run)
                // The labels' first read runs on the answer's thread, so no thread of it runs
                // beside a measured step and shifts its time or allocation.
                .labelling(Runnable::run)
                .open(project, () -> project);
    }

    void check(final Board board) {
        assertThat(board.issues()).as("every generated issue is mapped").hasSize(size);
        assertThat(board.stories()).as("linked stories grow with the board").hasSize(stories);
        assertThat(board.stories().getFirst().issues())
                .as("the first story's children")
                .hasSize(10);
        assertThat(board.faults()).as("the fixture maps without faults").isEmpty();
    }

    String changedId() {
        return REPOSITORY + "#" + (stories + 1);
    }

    @Override
    public void close() throws Exception {
        tracker.close();
    }
}
