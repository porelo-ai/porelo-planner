package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which executable the planner runs from is told from another one that took its place. */
class ExecutableStampTest {

    @TempDir Path dir;

    // Harm: the replaced executable is read as a file that is gone, so the update is never seen.
    @Test
    void theKernelsDeletedMarkOfAReplacedExecutableIsReadAsTheFileOfThatNameNow()
            throws IOException {
        final Path exe = Files.writeString(dir.resolve("planner"), "echo marker");

        assertThat(ExecutableStamp.of(exe + " (deleted)"))
                .as("the stamp of the file now standing there")
                .isPresent()
                .isEqualTo(ExecutableStamp.of(exe.toString()));
    }

    // Harm: a package that replaces the file by one of the same size and time is not seen.
    @Test
    void aFileReplacedBySameSizeAndTimeIsAnotherExecutable() throws IOException {
        final Path exe = Files.writeString(dir.resolve("planner"), "echo marker");
        final String before = ExecutableStamp.of(exe.toString()).orElseThrow();
        final Path next = Files.writeString(dir.resolve("next"), "echo marker");
        Files.setLastModifiedTime(next, Files.getLastModifiedTime(exe));

        Files.move(next, exe, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);

        assertThat(ExecutableStamp.of(exe.toString()))
                .as("the same size and time, another file")
                .isPresent()
                .get()
                .isNotEqualTo(before);
    }

    @Test
    void aFileThatIsNotThereGivesNoStamp() {
        assertThat(ExecutableStamp.of(dir.resolve("none").toString()))
                .as("no stamp, so no restart is judged")
                .isEmpty();
    }
}
