package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Agent reads over a fake store, without HTTP, paging or background refreshes. */
class BoardReadsServiceTest {
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger splits = new AtomicInteger();
    private final AtomicInteger refreshes = new AtomicInteger();
    private Board board = board("r1", "Keep the data.");

    /** Runs once, after the next read took its board and before that read is answered. */
    private Runnable afterRead = () -> {};

    private Projects projects;
    private BoardReads service;

    @BeforeEach
    void serve() {
        final PlanningStore store =
                new PlanningStore() {
                    @Override
                    public Board board() {
                        reads.incrementAndGet();
                        final Board read = board;
                        final Runnable then = afterRead;
                        afterRead = () -> {};
                        then.run();
                        return read;
                    }

                    @Override
                    public Board refresh() {
                        refreshes.incrementAndGet();
                        return board;
                    }
                };
        projects = new Projects((project, repository, branch) -> store);
        projects.put("alpha", "https://example.org/alpha.git", null);
        projects.put("beta", "https://example.org/beta.git", null);
        service =
                new BoardReads(
                        projects,
                        text -> {
                            splits.incrementAndGet();
                            return IssueTextSplit.INSTANCE.split(text);
                        });
        reads.set(0);
    }

    @AfterEach
    void close() {
        projects.forgetAll();
    }

    private static Board board(final String revision, final String text) {
        return new Board(
                new Revision(revision),
                new Workflow(List.of("Backlog", "Finished"), List.of(), List.of("Finished")),
                List.of(
                        new Story(
                                "ST1", "Story", "Backlog", "High", null, List.of("AA1"), "", null)),
                List.of(
                        new Issue(
                                "AA1", "alpha", "Issue", "Backlog", null, List.of(), null, null,
                                text)),
                new Work(Map.of(), List.of()),
                ProjectRepository.named(List.of("alpha")));
    }

    @Test
    void eachAnswerUsesExactlyOneHeldBoardAndNeverRefreshesIt() {
        // Harm: a read could mix revisions or unexpectedly reach a remote store.
        final List<Runnable> calls =
                List.of(
                        () ->
                                service.outline(
                                        "alpha",
                                        new AgentReads.Filters(List.of(), List.of(), List.of())),
                        () -> service.issueParts("alpha", "AA1"),
                        () -> service.breaches("alpha"),
                        () -> service.search("alpha", List.of("data")),
                        () -> service.query("alpha", "SELECT id FROM issues"));
        for (final Runnable call : calls) {
            reads.set(0);
            call.run();
            assertThat(reads.get()).as("one revision supplies the complete answer").isEqualTo(1);
        }
        assertThat(refreshes.get()).as("reads never fetch a board anew").isZero();
    }

    @Test
    void searchCachesAreLazySeparateByProjectAndUpdatedAfterTextChanges() {
        // Harm: a cached search could answer another project's text or text no longer held.
        assertThat(splits.get()).as("registering a project builds no search index").isZero();
        assertThat(service.search("alpha", List.of("data")).matches())
                .as("the held issue matches")
                .hasSize(1);
        service.search("alpha", List.of("keep"));
        assertThat(splits.get()).as("searches of one revision reuse their index").isEqualTo(1);
        service.search("beta", List.of("data"));
        assertThat(splits.get()).as("another project has its own index").isEqualTo(2);
        board = board("r2", "Preserve files.");
        assertThat(service.search("alpha", List.of("data")).matches())
                .as("old words no longer match")
                .isEmpty();
        assertThat(service.search("alpha", List.of("files")).matches())
                .as("new words match")
                .hasSize(1);
        assertThat(splits.get()).as("only the changed issue was split again").isEqualTo(3);
    }

    @Test
    void aSearchOfAnOlderBoardIsAnsweredFromItAndLeavesTheNewerBoardsIndexHeld() {
        // Harm: a search that read its board before a newer one was indexed puts the older index
        // back, so the next search answers from text no longer held until it indexes anew.
        service.search("alpha", List.of("data"));
        board = board("r2", "Preserve files.");
        afterRead =
                () -> {
                    board = board("r3", "Archive logs.");
                    assertThat(service.search("alpha", List.of("logs")).matches())
                            .as("the newer board is searched while the older search is under way")
                            .hasSize(1);
                };

        final BoardReads.SearchRead late = service.search("alpha", List.of("files"));

        assertThat(late.board().revision().value()).as("the late search's board").isEqualTo("r2");
        assertThat(late.matches()).as("the late search answers from its own board").hasSize(1);
        splits.set(0);
        assertThat(service.search("alpha", List.of("logs")).matches())
                .as("the newest board's words match")
                .hasSize(1);
        assertThat(splits.get())
                .as("the newest board's index is still held: nothing is split again")
                .isZero();
    }

    @Test
    void aProjectOpenedAnewKeepsNoIndexOfTheStoreRetired() {
        // Harm: the index of every project ever given stays in memory, and a project given anew
        // is searched from the index of the store before it.
        service.search("alpha", List.of("data"));
        service.search("beta", List.of("data"));
        splits.set(0);

        projects.reopen("alpha", () -> {});

        service.search("beta", List.of("data"));
        assertThat(splits.get()).as("another project's index is kept").isZero();
        service.search("alpha", List.of("data"));
        assertThat(splits.get()).as("the retired project's index was removed").isEqualTo(1);
    }

    @Test
    void aProjectGivenAnewWhileASearchAsksItsStoreIsNotHeldUpByTheSearch() {
        // Harm: a search asks its store while it holds the indexes, so a slow read of the store
        // holds up the project given anew, whose retire removes its index, and every other search.
        service.search("alpha", List.of("data"));
        board = board("r2", "Preserve files.");
        final AtomicBoolean givenAnew = new AtomicBoolean();
        afterRead =
                () ->
                        afterRead =
                                () -> {
                                    // The store is asked whether it holds the board searched.
                                    final Thread anew =
                                            Thread.ofVirtual()
                                                    .start(
                                                            () ->
                                                                    projects.reopen(
                                                                            "alpha", () -> {}));
                                    try {
                                        givenAnew.set(anew.join(Duration.ofSeconds(5)));
                                    } catch (final InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                };

        final BoardReads.SearchRead late = service.search("alpha", List.of("files"));

        assertThat(givenAnew.get())
                .as("the project was given anew while the search asked its store")
                .isTrue();
        assertThat(late.matches()).as("the search answers from its own board").hasSize(1);
        splits.set(0);
        service.search("alpha", List.of("files"));
        assertThat(splits.get())
                .as("the search that outlasted the retire kept no index: the board is split anew")
                .isEqualTo(1);
    }

    @Test
    void aSearchThatOutlastsItsProjectsRetireKeepsNoIndex() {
        // Harm: a search that read its board before the project was given anew puts its index in
        // after the retire removed the project's, so the retired store's index stays in memory and
        // answers the searches of the project given anew.
        afterRead = () -> projects.reopen("alpha", () -> {});

        final BoardReads.SearchRead late = service.search("alpha", List.of("data"));

        assertThat(late.matches()).as("the search answers from its own board").hasSize(1);
        splits.set(0);
        service.search("alpha", List.of("data"));
        assertThat(splits.get())
                .as("no index of the retired store is held: the board is split anew")
                .isEqualTo(1);
    }

    @Test
    void aStoreThatThrowsWhileAskedWhatItHoldsStillAnswersTheSearchAndKeepsNothing() {
        // Harm: a store that cannot say what it holds fails a search whose board was read
        // already, or its board is kept as the newest though nothing says it is.
        service.search("alpha", List.of("data"));
        board = board("r2", "Preserve files.");
        afterRead =
                () ->
                        afterRead =
                                () -> {
                                    throw new IllegalStateException("the store cannot answer");
                                };

        final BoardReads.SearchRead read = service.search("alpha", List.of("files"));

        assertThat(read.matches()).as("the search answers from the board it read").hasSize(1);
        splits.set(0);
        service.search("alpha", List.of("files"));
        assertThat(splits.get())
                .as("the index of the unconfirmed board was not kept: the issue is split again")
                .isEqualTo(1);
    }

    @Test
    void aQueryReturnsTheBoardRevisionAndRunGenerationItRead() {
        // Harm: a query continuation could be tied to a different generation than its rows.
        final var read = service.query("alpha", "SELECT id FROM issues");
        assertThat(read.revision()).as("the rows' board revision").isEqualTo("r1");
        assertThat(read.generation())
                .as("the runs' generation")
                .isEqualTo(projects.work("alpha").snapshot().generation());
        assertThat(read.answer().rows())
                .as("the issue on that board")
                .containsExactly(List.of("AA1"));
    }
}
