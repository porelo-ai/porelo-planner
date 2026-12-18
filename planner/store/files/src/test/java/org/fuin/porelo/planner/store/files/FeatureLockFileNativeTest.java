package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** A feature's lock shared through the system's own calls, in a native image as on the JVM. */
class FeatureLockFileNativeTest {

    @TempDir Path directory;

    // Prevents a native planner from failing at its first running plan for want of the call's
    // registration, or from holding a lock the removal does not see.
    @Test
    @EnabledOnOs(OS.LINUX)
    void holdsAgainstAnotherProcessUntilClosedAndFindsNoMissingFile() throws Exception {
        final Path file = Files.createFile(directory.resolve("matrix.lock"));
        assertThat(FeatureLockFile.share(directory.resolve("forge.lock")))
                .as("no such file")
                .isEqualTo(new FeatureLockFile.Missing());

        final FeatureLockFile.Outcome outcome = FeatureLockFile.share(file);
        assertThat(outcome).as("shared").isInstanceOf(FeatureLockFile.Locked.class);
        assertThat(exclusive(file)).as("another process's exclusive try").isEqualTo(1);

        ((FeatureLockFile.Locked) outcome).lock().close();
        assertThat(exclusive(file)).as("once closed").isZero();
    }

    private static int exclusive(final Path file) throws Exception {
        final Process flock =
                new ProcessBuilder("flock", "-x", "-n", file.toString(), "true").start();
        assertThat(flock.waitFor(10, TimeUnit.SECONDS)).as("flock answers").isTrue();
        return flock.exitValue();
    }
}
