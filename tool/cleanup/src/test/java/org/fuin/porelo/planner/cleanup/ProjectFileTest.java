package org.fuin.porelo.planner.cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The repositories the clean-up clones: only a central it can clone anonymously over https. */
class ProjectFileTest {

    private static String file(final String own, final String other) {
        return "project:\n  central: \""
                + own
                + "\"\nrepositories:\n  other:\n    central: \""
                + other
                + "\"\n";
    }

    private static ProjectFile of(final String other) {
        return ProjectFile.read(file("https://git.example.org/acme/plans.git", other));
    }

    @Test
    void eachShapeIsReadAsItsHttpsAddressWithTheOwnRepositoryFirst() {
        // Harm: a repository cloned from another address than the project names, or left out, so a
        // pin in it is missed.
        assertThat(of("git@git.example.org:acme/widget.git").repositories())
                .containsExactly(
                        java.util.Map.entry("plans", "https://git.example.org/acme/plans"),
                        java.util.Map.entry("widget", "https://git.example.org/acme/widget"));
        assertThat(of("ssh://git@git.example.org:2222/acme/Widget.git").repositories())
                .containsEntry("widget", "https://git.example.org/acme/Widget");
        assertThat(of("https://Git.Example.Org:08443/acme/widget").repositories())
                .containsEntry("widget", "https://git.example.org:8443/acme/widget");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://git.example.org:0/acme/widget.git",
                "https://git.example.org:65536/acme/widget.git",
                "https://git.example.org:123456/acme/widget.git",
                "https://git.example.org/acme/../widget.git",
                "git@git.example.org:../widget",
                "https://git.example.org/acme/.git",
                "https://git.example.org/",
                "file:///x",
                "https://me:secret@git.example.org/acme/widget.git"
            })
    void aCentralThatIsNoCloneAddressRefusesTheFile(final String central) {
        // Harm: an address that is no clone URL, or climbs out of its owner, handed to git by the
        // workflow.
        assertThatThrownBy(() -> of(central))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("repositories.other: ");
    }

    @Test
    void aPathLongerThanTheStoreTakesRefusesTheFile() {
        // Harm: a repository the planner would refuse cloned by the clean-up.
        assertThatThrownBy(() -> of("https://git.example.org/" + "d/".repeat(300) + "x.git"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too long");
    }

    @Test
    void twoCentralsOfOneNameRefuseTheFile() {
        // Harm: two repositories collapsed into one checkout, one of them never read for pins.
        assertThatThrownBy(() -> of("https://git.example.org/acme/Plans.git"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate repository plans");
    }

    @Test
    void aCentralNamingNoRepositoryRefusesTheFile() {
        // Harm: a checkout under a name that is no folder name.
        assertThatThrownBy(() -> of("https://git.example.org/acme/_x.git"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("names no repository");
    }
}
