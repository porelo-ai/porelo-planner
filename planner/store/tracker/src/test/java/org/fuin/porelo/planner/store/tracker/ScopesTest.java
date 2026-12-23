package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** Which of a tracker's scopes is which repository of the project, both ways. */
class ScopesTest {

    private static final String FORGE = "https://forge.example";

    private static final String OTHER_FORM = FORGE + "/projects/ORG/repos/";

    private static ProjectConfig config(final String... scopes) {
        return new ProjectConfig(
                        URI.create(FORGE),
                        "example-org",
                        "c0ffee0",
                        new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                        ProjectRepository.named(List.of("app", "app-lib")),
                        Map.of(),
                        Map.of())
                .withScopes(Arrays.stream(scopes).map(ScopeRef::new).toList());
    }

    private static void assertBothWays(
            final ProjectConfig config, final String repository, final String scope) {
        assertThat(Scopes.of(config, repository).value())
                .as("the scope of %s", repository)
                .isEqualTo(scope);
        assertThat(Scopes.repository(config, new ScopeRef(scope)))
                .as("the repository of %s", scope)
                .isEqualTo("example-org/" + repository);
    }

    // Harm: an issue is made in, or read as one of, another repository than the person chose.
    @Test
    void aScopeOfAnyFormIsItsRepositoryBothWays() {
        final ProjectConfig other = config(OTHER_FORM + "app", OTHER_FORM + "app-lib");
        assertBothWays(other, "app", OTHER_FORM + "app");
        assertBothWays(other, "app-lib", OTHER_FORM + "app-lib");

        final ProjectConfig bare = config("ORG:app", "ORG:app-lib");
        assertBothWays(bare, "app", "ORG:app");
        assertBothWays(bare, "app-lib", "ORG:app-lib");
    }

    // Harm: a repository without an issue on the board yet, which the tracker does not name, takes
    // no new issue.
    @Test
    void aRepositoryTheTrackerDoesNotNameIsItsAddress() {
        final ProjectConfig config = config(FORGE + "/example-org/app");
        assertBothWays(config, "app", FORGE + "/example-org/app");
        assertBothWays(config, "app-lib", FORGE + "/example-org/app-lib");
    }

    // Harm: another owner's repository of the same name is taken for the project's, so its issues
    // stand on the board and a save writes to a stranger's repository.
    @Test
    void anotherOwnersOrForgesRepositoryOfTheSameNameIsNeverTheProjects() {
        for (final String stranger :
                List.of(FORGE + "/other-org/app", "https://elsewhere.example/x/y/z/app")) {
            final ProjectConfig config = config(stranger);

            assertThat(Scopes.of(config, "app").value())
                    .as("the project's own beside %s", stranger)
                    .isEqualTo(FORGE + "/example-org/app");
            assertThat(Scopes.repository(config, new ScopeRef(stranger)))
                    .as("%s", stranger)
                    .doesNotStartWith("example-org/");
        }
    }

    // Harm: of two scopes that end in one name a guess is taken, so issues of the wrong one are
    // shown and written.
    @Test
    void aNameTwoScopesEndInTellsNeither() {
        final ProjectConfig config =
                config(FORGE + "/projects/ONE/repos/app", FORGE + "/projects/TWO/repos/app");

        assertThat(Scopes.of(config, "app").value())
                .as("neither is taken")
                .isEqualTo(FORGE + "/example-org/app");
        assertThat(Scopes.repository(config, new ScopeRef(FORGE + "/projects/TWO/repos/app")))
                .as("no repository of the project")
                .isEqualTo("projects/TWO/repos/app");
    }
}
