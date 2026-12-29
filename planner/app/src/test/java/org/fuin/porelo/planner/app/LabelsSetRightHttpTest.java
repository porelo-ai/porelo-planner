package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.RepositoryWarning;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A repository's labels set right over HTTP, through the queue and the tracker's own store. */
class LabelsSetRightHttpTest {

    @TempDir private Path state;

    @Test
    void theStreamHasTheBoardWithoutTheWarningOnceTheSaveIsAnswered() throws Exception {
        // Harm: the window says the labels were set right while its board goes on warning of them.
        final String repository = WritePathRig.REPOSITORIES.getFirst();
        try (WritePathRig rig = new WritePathRig(state);
                Changes.Subscription window = rig.subscribe()) {
            assertThat(window.first().repositoryWarnings())
                    .as("the warnings before")
                    .extracting(RepositoryWarning::repository)
                    .contains(repository);
            final String body = WritePaths.corrected(rig, WritePaths.unlabeled(0));

            rig.call("POST", "/corrections", List.of(), body);

            assertThat(window.next(Duration.ZERO))
                    .as("the board told by the time the save is answered")
                    .hasValueSatisfying(
                            board ->
                                    assertThat(board.repositoryWarnings())
                                            .extracting(RepositoryWarning::repository)
                                            .doesNotContain(repository));
        }
    }
}
