package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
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
import org.junit.jupiter.api.Test;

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
}
