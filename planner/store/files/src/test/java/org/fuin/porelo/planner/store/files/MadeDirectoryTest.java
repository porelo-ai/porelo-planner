package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** The directories the planner makes for its items and its state, as a power cut leaves them. */
@EnabledOnOs(OS.LINUX)
class MadeDirectoryTest {

    @TempDir Path temp;

    private final List<Path> forced = new ArrayList<>();

    private boolean fails;

    private final PrivateFiles files =
            new PosixPrivateFiles(
                    new DiskForce() {
                        @Override
                        public void directory(final Path directory) throws IOException {
                            forced.add(directory);
                            if (fails) {
                                throw new IOException("the disk takes no directory");
                            }
                            super.directory(directory);
                        }
                    },
                    path -> false);

    private Path made(final PrivateFiles.Kind kind) {
        return files.directories(temp.resolve("a/base"), true, kind, List.of("steps", "alpha"));
    }

    @Test
    void eachDirectoryMadeForItemsOrStateHasItsParentForcedOnce() {
        // Harm: a power cut takes the directory itself away, with every save in it that was
        // answered as saved.
        for (final PrivateFiles.Kind kind :
                List.of(PrivateFiles.Kind.DATA, PrivateFiles.Kind.STATE)) {
            forced.clear();
            final Path base = temp.resolve(kind.name());

            files.directories(base.resolve("base"), true, kind, List.of("steps", "alpha"));

            assertThat(forced)
                    .as("the parents of what was made for %s", kind)
                    .containsExactlyInAnyOrder(
                            temp, base, base.resolve("base"), base.resolve("base/steps"));
            forced.clear();
            files.directories(base.resolve("base"), true, kind, List.of("steps", "alpha"));
            assertThat(forced).as("nothing made, nothing forced").isEmpty();
        }
    }

    @Test
    void aDirectoryWhoseParentCannotBeForcedIsMadeAnewByTheNextCall() {
        // Harm: the next call finds the directory there and answers saves in it, though a power cut
        // may still take it away.
        fails = true;
        for (int call = 0; call < 2; call++) {
            forced.clear();
            assertThatThrownBy(() -> made(PrivateFiles.Kind.DATA))
                    .as("a base that may not last")
                    .isInstanceOf(UncheckedIOException.class);
            assertThat(forced).as("a parent was to be forced").isNotEmpty();
        }
        fails = false;
        made(PrivateFiles.Kind.DATA);

        fails = true;
        for (int call = 0; call < 2; call++) {
            forced.clear();
            assertThatThrownBy(
                            () ->
                                    files.directories(
                                            temp.resolve("a/base"),
                                            true,
                                            PrivateFiles.Kind.DATA,
                                            List.of("steps", "beta")))
                    .as("a project's directory that may not last")
                    .isInstanceOf(UncheckedIOException.class);
            assertThat(forced)
                    .as("the parent of the one directory missing")
                    .containsExactly(temp.resolve("a/base/steps"));
        }
    }
}
