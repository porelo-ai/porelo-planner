package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

class IssuesStoreOpenerTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    /** How often the person's token was asked of its source. */
    private final AtomicInteger asked = new AtomicInteger();

    private final TokenHold tokens =
            new TokenHold(
                    origin -> {
                        asked.incrementAndGet();
                        return "invented-token-0123456789";
                    },
                    Duration.ofMinutes(1));

    private final MemoryTracker memory = new MemoryTracker(List.of("Idea", "Finished"));

    private final CountingTracker counting = new CountingTracker(memory);

    /** How often a board's tracker was opened. */
    private final AtomicInteger opened = new AtomicInteger();

    private final IssuesStoreOpener opener =
            new IssuesStoreOpener(
                    tokens,
                    (access, board) -> {
                        opened.incrementAndGet();
                        return counting;
                    },
                    instance -> null,
                    Duration.ofSeconds(1));

    private static TrackedProject project(final String board) {
        return project(URI.create("https://github.com"), board);
    }

    private static TrackedProject project(final URI forge, final String board) {
        return new TrackedProject(
                forge,
                "example-org",
                IssuesStoreOpener.KIND,
                "7",
                ProjectRepository.named(List.of("example-project")),
                WORKFLOW,
                new Work(Map.of(), List.of()),
                "c0ffee0",
                states -> null,
                "github",
                board);
    }

    // Harm: a planner.yml in a repository sends the person's token for the forge to a board on
    // another host, which reads it from the call.
    @Test
    void aBoardOnAnotherHostThanTheForgeIsRefused() {
        for (final String board :
                List.of(
                        "https://example.org/orgs/example-org/projects/7",
                        "https://github.com:8443/orgs/example-org/projects/7",
                        "https://github.com")) {
            final TrackedProject project = project(board);
            assertThatThrownBy(() -> opener.open(project, () -> project))
                    .as(board)
                    .isInstanceOf(StoreException.Unreadable.class)
                    .hasMessageContaining("another host");
        }
        assertThat(opened.get()).as("no tracker was opened").isZero();
        assertThat(asked.get()).as("no token was asked").isZero();
    }

    // Harm: a project on an Enterprise Server answering on a port of its own is refused as a
    // board on another host, though board and forge share the origin, port included.
    @Test
    void aBoardOnTheForgesOwnPortIsTaken() {
        final TrackedProject project =
                project(
                        URI.create("https://ghes.example:8443"),
                        "https://ghes.example:8443/orgs/example-org/projects/7");

        assertThatCode(() -> opener.open(project, () -> project)).doesNotThrowAnyException();
    }

    // Harm: a locked vault leaves the person's token held for adapter projects, so calls go on
    // with a token the person locked away.
    @Test
    void aLockedVaultDropsTheTokenHeld() {
        final URI forge = URI.create("https://github.com");
        tokens.token(forge);

        opener.vaultLocked();
        tokens.token(forge);

        assertThat(asked.get()).as("the token asked again after the vault was locked").isEqualTo(2);
    }

    @Test
    void aPollOnAnAdapterThatLostItsCacheFillsItAndAsksAgain() throws InterruptedException {
        // Harm: after the adapter restarts, every poll fails on its empty cache and the board
        // stays unconfirmed until the person reloads it.
        final ColdCache restarting = new ColdCache(memory);
        final CountingTracker adapter = new CountingTracker(restarting);
        final IssuesStoreOpener cold =
                new IssuesStoreOpener(
                        tokens,
                        (access, board) -> adapter,
                        instance -> null,
                        Duration.ofSeconds(1));
        final TrackedProject project = project("https://github.com/orgs/example-org/projects/7");
        final org.fuin.porelo.planner.store.PlanningStore store = cold.open(project, () -> project);
        final java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
        store.whenChanged(read::countDown);
        store.board();
        assertThat(read.await(10, java.util.concurrent.TimeUnit.SECONDS))
                .as("the labels read after the first board")
                .isTrue();
        restarting.drop();
        adapter.reset();

        store.poll();

        assertThat(adapter.reads())
                .as("the poll's reads: its question, the fill, its question again")
                .extracting(view -> view.getClass().getSimpleName())
                .containsExactly("ChangedSince", "WholeBoard", "ChangedSince");
    }

    @Test
    void anOpenerKeepsTheLabelsAndReadsThemOnceAtTheFirstReadThroughTheTracker()
            throws InterruptedException {
        // Harm: a project over the issues interface keeps no repository's labels, so no label
        // warning is shown, or reads them of another scope than the repository's, or at every
        // read of the board.
        final TrackedProject project = project("https://github.com/orgs/example-org/projects/7");
        final org.fuin.porelo.planner.store.PlanningStore store =
                opener.open(project, () -> project);
        final java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
        store.whenChanged(read::countDown);

        store.board();
        assertThat(read.await(10, java.util.concurrent.TimeUnit.SECONDS))
                .as("the labels read after the first board")
                .isTrue();
        store.board();

        assertThat(store.keepsRepositoryLabels()).as("the repositories' labels kept").isTrue();
        assertThat(counting.reads(org.fuin.porelo.issues.api.view.View.Labels.class))
                .as("the labels read once, of the repository's own scope")
                .containsExactly(
                        new org.fuin.porelo.issues.api.view.View.Labels(
                                new org.fuin.porelo.issues.api.model.ScopeRef(
                                        "https://github.com/example-org/example-project")));
    }
}
