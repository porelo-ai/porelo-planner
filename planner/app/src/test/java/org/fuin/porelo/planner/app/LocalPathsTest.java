package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class LocalPathsTest {

    private static final Map<String, String> POSIX =
            Map.of("HOME", "/home/alice", "XDG_STATE_HOME", "/home/alice/state");

    @Test
    void aPathUnderTheHomeIsNamedFromTheHome() {
        // Prevents the account's name from reaching an answer through its home path.
        final String shown =
                LocalPaths.of(POSIX)
                        .relative("/home/alice/.local is reached through a link, as /home/alice/x");
        assertThat(shown)
                .as("both paths are named from the home")
                .contains("~/.local", "~/x")
                .doesNotContain("/home/alice");
    }

    @Test
    void aPathUnderTheStateDirectoryIsNamedFromItsVariable() {
        // Prevents the account's name from reaching an answer through its state directory.
        final String shown =
                LocalPaths.of(POSIX).relative("/home/alice/state/porelo-planner has mode");
        assertThat(shown)
                .as("the deeper base names the path")
                .contains("$XDG_STATE_HOME/porelo-planner")
                .doesNotContain("alice");
    }

    @Test
    void aPathUnderTheDataDirectoryIsNamedFromItsVariable() {
        // Harm: a local project's items directory, refused, names the account in the answer.
        final String shown =
                LocalPaths.of(Map.of("HOME", "/home/alice", "XDG_DATA_HOME", "/data/alice"))
                        .relative("/data/alice/porelo-planner/items/p has mode rwxr-x---");
        assertThat(shown)
                .as("the data directory names the path")
                .contains("$XDG_DATA_HOME/porelo-planner/items/p")
                .doesNotContain("alice");
    }

    @Test
    void aSiblingWhoseNameStartsLikeTheHomeIsNotTakenForIt() {
        // Prevents another account's path from passing as the home's while keeping its name.
        final String shown =
                LocalPaths.of(POSIX).relative("/home/alicebob/x belongs to account 1001");
        assertThat(shown)
                .as("a path outside every base is not named at all")
                .doesNotContain("alicebob")
                .doesNotContain("~");
    }

    @Test
    void aPathWithASpaceUnderNoBaseLeavesNoPartOfItself() {
        // Prevents another account's directory name from reaching an answer through its second
        // word.
        final String shown =
                LocalPaths.of(POSIX)
                        .relative(
                                "/srv/jane doe/porelo/x is not a directory, as D:\\Data Dir\\jo\\y");
        assertThat(shown)
                .as("both paths go whole, the reason stays")
                .doesNotContain("doe")
                .doesNotContain("porelo")
                .doesNotContain("Dir")
                .doesNotContain("jo")
                .contains("is not a directory");
    }

    @Test
    void aPathUnderNoBaseIsLeftUnnamedButTheReasonStays() {
        // Prevents a directory above the home from carrying the account's layout into an answer.
        final String shown =
                LocalPaths.of(POSIX)
                        .relative("/home is a directory its group or others can write, without");
        assertThat(shown)
                .as("the path goes, what was wrong with it stays")
                .doesNotContain("/home")
                .contains("can write");
    }

    @Test
    void controlCharactersInAPathAreNotPassedOn() {
        // Prevents a directory's name from forging lines or reordering text in what shows it.
        final String shown = LocalPaths.of(POSIX).relative("/home/alice/a\nb\u202ec is not a file");
        assertThat(shown)
                .as("control and format characters are replaced")
                .doesNotContain("\n", "\u202e");
    }

    @Test
    void aPathGluedToTheWordOrDashBeforeItIsStillNamed() {
        // Harm: an absolute path, and with it the account's name, reaches an answer because a
        // word's full stop or a dash stands right before it.
        final String shown =
                LocalPaths.of(POSIX)
                        .relative("The record was refused./home/alice/x and -/srv/jane/y stays");
        assertThat(shown)
                .as("both glued paths are named, the words kept")
                .contains("refused.~/x", "-" + LocalPaths.OUTSIDE)
                .doesNotContain("alice", "jane");
    }

    @Test
    void aRelativePathAndAUrlAreLeftAsTheyAre() {
        // Harm: a relative path or a forge's address replaced, so the answer no longer says what
        // was refused.
        final String shown =
                LocalPaths.of(POSIX)
                        .relative("./x and ../y and ~/z refused by https://example.org/a/b");
        assertThat(shown)
                .as("nothing here is an absolute local path")
                .isEqualTo("./x and ../y and ~/z refused by https://example.org/a/b");
    }

    @Test
    void aFileAddressNamesItsPathAsAnyPathIs() {
        // Harm: a file address passes a person's home directory and account name on unhidden.
        final String shown =
                LocalPaths.of(POSIX).relative("read file:///home/alice/x and file:///srv/jane/y");
        assertThat(shown)
                .as("the paths behind file: are named, not passed on")
                .doesNotContain("alice", "jane")
                .contains("~/x", LocalPaths.OUTSIDE);
    }
}
