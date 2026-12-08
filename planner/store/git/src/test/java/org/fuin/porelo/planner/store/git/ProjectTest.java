package org.fuin.porelo.planner.store.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Guards how a project file names its repositories and refuses what it cannot take. */
class ProjectTest {
    // Prevents a project file with or without issue prefixes under a repository from reading
    // differently, since the planner reads none.
    @Test
    void aProjectFileReadsTheSameWithOrWithoutIssuePrefixes() {
        final String with =
                "project:\n  central: git@github.com:porelo-ai/porelo-project.git\n"
                        + "repositories:\n  other:\n"
                        + "    central: git@github.com:porelo-ai/porelo-other.git\n"
                        + "    issues: [ZZ, AA]\n  third:\n"
                        + "    central: git@github.com:porelo-ai/porelo-third.git\n"
                        + "    issues: [lower, 7, \"\"]\n";
        final String without =
                "project:\n  central: git@github.com:porelo-ai/porelo-project.git\n"
                        + "repositories:\n  other:\n"
                        + "    central: git@github.com:porelo-ai/porelo-other.git\n  third:\n"
                        + "    central: git@github.com:porelo-ai/porelo-third.git\n";

        assertThat(Project.read(with))
                .as("prefixes, even ill-formed ones, change nothing the planner reads")
                .isEqualTo(Project.read(without));
        assertThat(Project.read(without).centrals().keySet())
                .as("the repositories in the file's order, the own one first")
                .containsExactly("porelo-project", "porelo-other", "porelo-third");
    }

    private static Project readCentral(String central) {
        return Project.read(
                "project:\n  central: git@git.example.org:acme/plans.git\n"
                        + "repositories:\n  other:\n    central: \""
                        + central
                        + "\"\n    issues: [AB]\n");
    }

    // Harm: a project Porelo takes, whose file names no other repository, is refused, and its board
    // never opens.
    @Test
    void aProjectFileWithoutRepositoriesHasItsOwnRepositoryAlone() {
        final String text =
                """
                project:
                  name: "plans"
                  central: "https://git.example.org/acme/plans.git"
                image:
                  from: "ubuntu:24.04"
                """;

        assertThat(Project.read(text).centrals().keySet()).containsExactly("plans");
        assertThat(Project.folders(text)).containsExactly(java.util.Map.entry("plans", "plans"));
    }

    // Prevents a project whose repositories live on another host and owner from losing its board.
    @Test
    void aProjectWhoseCentralsLiveOnAnotherHostAndOwnerIsReadWithTheirNames() {
        final Project project =
                Project.read(
                        """
                project:
                  central: "git@git.example.org:acme/plans.git"
                repositories:
                  api:
                    central: "https://git.example.org/acme/widget-api.git"
                    issues: [WA]
                  ui:
                    central: "ssh://git@git.example.org:2222/acme/team/widget-ui"
                    issues: [WU]
                """);

        assertThat(project.centrals().keySet())
                .as("each repository named by its central's last path part, without .git")
                .containsExactly("plans", "widget-api", "widget-ui");
    }

    // Prevents a central in one of the clone URL shapes Git takes from being refused or misnamed.
    @ParameterizedTest
    @CsvSource({
        "https://git.example.org/acme/widget.git, widget",
        "https://git.example.org:8443/acme/tools/widget, widget",
        "ssh://git@git.example.org:2222/acme/widget.git, widget",
        "ssh://git.example.org/acme/widget.js.git, widget.js",
        "git@git.example.org:acme/widget.git, widget",
        "git@git.example.org:/srv/acme/widget, widget",
        "https://github.com/Acme/Widget-T.git, widget-t"
    })
    void eachCloneUrlShapeIsReadWithItsName(String central, String name) {
        final Project project = readCentral(central);

        assertThat(project.centrals().keySet())
                .as("the repository named by the central's last path part")
                .containsExactly("plans", name);
        assertThat(project.central(name)).as("the central kept as written").isEqualTo(central);
    }

    // Prevents a central that is no clone URL from reaching Git, a file name or a link.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "file:///x",
                "https://git.example.org/",
                "https://git.example.org",
                "https://git.example.org/acme/.git",
                "git@git.example.org:../x",
                "https://git.example.org/acme/../x.git",
                "ssh://git@git.example.org/acme/a..b.git",
                "git@git.example.org:acme/.hidden",
                "git.example.org:acme/x.git",
                "ftp://git.example.org/acme/x.git",
                "https://git.example.org/acme/x y.git",
                "https://git.example.org/acme/x\\u0007.git",
                "-oProxyCommand@git.example.org:acme/x.git",
                "https://git.example.org/acme/-x.git",
                "https://git.example.org/acme/./x.git"
            })
    void aCentralThatIsNoCloneUrlIsRefusedNamingItsKeyAndValue(String central) {
        assertThatThrownBy(() -> readCentral(central))
                .as("the refusal names where the central stands and what it says")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("project.yml repositories.other: central ")
                .hasMessageContaining(central.substring(central.lastIndexOf('@') + 1))
                .hasMessageNotContaining(String.valueOf((char) 7));
    }

    // Prevents one repository named in two spellings from becoming two clones under one folder.
    @Test
    void twoCentralsWhoseNamesDifferOnlyInCaseAreRefusedAsOneRepository() {
        assertThatThrownBy(
                        () ->
                                Project.read(
                                        "project:\n  central: git@git.example.org:acme/plans.git\n"
                                                + "repositories:\n"
                                                + "  one:\n    central:"
                                                + " https://git.example.org/acme/Widget.git\n"
                                                + "    issues: [AB]\n"
                                                + "  two:\n    central:"
                                                + " https://git.example.org/acme/widget.git\n"
                                                + "    issues: [CD]\n"))
                .as("the second spelling of one repository")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate repository widget");
    }

    // Prevents a credential in a refused central of any shape from being shown in the refusal.
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "https://ghp_secretToken@git.example.org/acme/x.git | ghp_secretToken",
                "https://my-token@git.example.org/acme/x.git | my-token",
                "me:s3cret@git.example.org:acme/x.git | s3cret",
                "ssh://me:s3cret@git.example.org/acme/x.git | s3cret",
                "https://me:pa@ssword@git.example.org/acme/x.git | ssword",
                "https://me:pa@ssword@git.example.org/acme/x.git | pa@",
                "https://me:pa/ssword@git.example.org/acme/x.git | ssword",
                "https://git.example.org/acme/x.git?access_token=s3cret | s3cret",
                "https://git.example.org/acme/x.git#s3cret | s3cret",
                "https://me:pa#ssword@git.example.org/acme/x.git | ssword",
                "https://git.example.org/acme/x.git?access_token=s3c@ret | ret"
            })
    void aRefusedCentralNamesItsKeyAndNeverItsCredential(String central, String secret) {
        assertThatThrownBy(() -> readCentral(central))
                .as("the key is named, the credential %s is not", secret)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("project.yml repositories.other: central ")
                .hasMessageNotContaining(secret);
    }

    // Prevents a central that cannot be split safely from being shown in part.
    @Test
    void aCentralWithAnAtAfterItsQueryIsNotShownAtAll() {
        assertThatThrownBy(
                        () ->
                                readCentral(
                                        "https://git.example.org/acme/x.git?access_token=s3c@ret"))
                .as("neither the part before the '@' nor the part after it is shown")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("project.yml repositories.other: central <not shown> ");
    }

    // Prevents a central whose repository name Ids refuses from failing later without its key.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "git@git.example.org:-acme/x.git",
                "git@git.example.org:x",
                "https://git.example.org:0/acme/x.git",
                "https://git.example.org:65536/acme/x.git",
                "ssh://git@git.example.org:99999/acme/x.git"
            })
    void aCentralGitOrTheStoreWouldRefuseLaterIsRefusedNamingItsKey(String central) {
        assertThatThrownBy(() -> readCentral(central))
                .as("refused while project.yml is read, naming the key and the value")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("project.yml repositories.other: central ")
                .hasMessageContaining(central.substring(central.lastIndexOf('@') + 1) + " ");
    }

    // Prevents a central whose path is longer than the store's clone URL takes from failing later.
    @Test
    void aCentralWithAPathLongerThanACloneUrlTakesIsRefusedNamingItsKey() {
        final String central = "https://git.example.org/acme/" + "d/".repeat(300) + "x.git";

        assertThatThrownBy(() -> readCentral(central))
                .as("refused while project.yml is read, naming the key")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("project.yml repositories.other: central https://");
    }

    // Prevents a huge value from filling a log line and a separator from breaking it.
    @Test
    void aRefusalShowsALongValueCutAndEveryLineSeparatorAndFormatCharacterEscaped() {
        final String central = "https://git.example.org/acme/" + "y ".repeat(5000);
        final String escaped = "https://git.example.org/acme/x\\u2028y\\U000E0001z.git";

        assertThatThrownBy(() -> readCentral(central))
                .as("the value cut")
                .isInstanceOf(IllegalArgumentException.class)
                .message()
                .hasSizeLessThan(400);
        assertThatThrownBy(() -> readCentral(escaped))
                .as("a line separator and a supplementary format character escaped")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("x\\u2028y\\udb40\\udc01z")
                .hasMessageNotContaining("\u2028")
                .hasMessageNotContaining(new String(Character.toChars(0xE0001)));
    }

    // Prevents the own repository's refusal from naming another key than the file says.
    @Test
    void aRefusedOwnCentralIsNamedUnderProjectYmlsProjectKey() {
        assertThatThrownBy(() -> Project.read("project:\n  central: file:///x\nrepositories: {}\n"))
                .as("the refusal names the file and the key")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("project.yml project: central file:///x ");
    }

    // Prevents a password in a refused central from being shown in the refusal.
    @Test
    void aRefusedCentralWithAPasswordIsNamedWithoutIt() {
        assertThatThrownBy(() -> readCentral("https://me:s3cret@git.example.org/acme/x.git"))
                .as("the key and the address are named, the password is not")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("project.yml repositories.other: central ")
                .hasMessageContaining("git.example.org/acme/x.git")
                .hasMessageNotContaining("s3cret");
    }
}
