package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.cache.BoardCopy;
import org.fuin.porelo.planner.store.cache.CopyFiles;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IssuesStoreOpenerTest {

    private static final Workflow WORKFLOW =
            new Workflow(
                    List.of("Idea", "Finished"),
                    List.of(new Workflow.Phase("All", List.of("Idea", "Finished"))),
                    List.of("Finished"));

    private final AtomicInteger locked = new AtomicInteger();

    private final TokenSource tokens =
            new TokenSource() {
                @Override
                public String token(final URI origin) {
                    return "invented-token-0123456789";
                }

                @Override
                public void locked() {
                    locked.incrementAndGet();
                }
            };

    private final AtomicInteger asked = new AtomicInteger();

    private final IssuesStoreOpener opener =
            new IssuesStoreOpener(
                    tokens,
                    name -> {
                        asked.incrementAndGet();
                        return new FakeIssues();
                    },
                    (issues, access, board, states) ->
                            new IssuesBoardReader(issues, access, board, states),
                    (issues, access, board, touched, repositoryScope) ->
                            new IssuesBoardWriter(issues, access, board, touched, repositoryScope),
                    Duration.ofSeconds(1));

    private static TrackedProject project(final String board) {
        return new TrackedProject(
                URI.create("https://github.com"),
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
        assertThat(asked.get()).as("no adapter was asked").isZero();
    }

    // Harm: a locked vault leaves the person's token held for adapter projects, so calls go on
    // with a token the person locked away.
    @Test
    void aLockedVaultIsPassedToTheTokens() {
        opener.vaultLocked();
        assertThat(locked.get()).isEqualTo(1);
    }

    @TempDir Path directory;

    // Harm: a project over an adapter keeps no copy of its board, so a start with the vault
    // locked serves nothing, or keeps no repository's labels, so no label warning is shown.
    @Test
    void anOpenerKeepingCopiesOpensAStoreThatWritesItsBoardsCopyAndKeepsTheLabels() {
        final String board = "https://github.com/orgs/example-org/projects/7";
        final FakeIssues issues = new FakeIssues();
        issues.board(board)
                .field(
                        FieldNames.STATUS,
                        org.fuin.porelo.issues.api.BoardField.Kind.SELECT,
                        "Idea",
                        "Finished");
        final BoardCopies copies =
                new BoardCopies(
                        directory,
                        new CopyFiles() {
                            @Override
                            public FileAttribute<?>[] ownerOnlyFile() {
                                return new FileAttribute<?>[0];
                            }

                            @Override
                            public void requireOwnFile(final Path file, final boolean alone) {}
                        });
        final IssuesStoreOpener keeping =
                new IssuesStoreOpener(
                                tokens,
                                name -> issues,
                                (service, access, scope, states) ->
                                        new IssuesBoardReader(service, access, scope, states),
                                (service, access, scope, touched, repositoryScope) ->
                                        new IssuesBoardWriter(
                                                service, access, scope, touched, repositoryScope),
                                Duration.ofSeconds(1))
                        .keepingCopies(() -> copies);
        final TrackedProject project = project(board);

        final org.fuin.porelo.planner.store.PlanningStore store =
                keeping.open(project, () -> project);
        store.refresh();

        assertThat(waitFor(copies, new BoardCopy.Project("github.com", "example-org", 7)))
                .as("the board's copy after a whole read, written by a thread of its own")
                .isTrue();
        assertThat(store.keepsRepositoryLabels()).as("the repositories' labels kept").isTrue();
        assertThat(issues.calls(FakeIssues.Fn.LABELS))
                .as("the labels read at the first read, one call per repository")
                .isEqualTo(1);
    }

    /** Waits up to five seconds for the copy, which a thread of its own writes. */
    private static boolean waitFor(final BoardCopies copies, final BoardCopy.Project project) {
        final long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < until) {
            if (copies.read(project, "c0ffee0").isPresent()) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }
}
