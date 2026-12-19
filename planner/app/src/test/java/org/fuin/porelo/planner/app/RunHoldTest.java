package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A run begun while the machine does other work gives figures of that work, not of the planner. */
class RunHoldTest {

    @TempDir Path folder;

    private final List<String> told = new ArrayList<>();

    @Test
    void waitsUntilTheFileIsGoneAndTellsItOnce() throws Exception {
        final Path file = Files.createFile(folder.resolve("hold"));
        final AtomicInteger looks = new AtomicInteger();

        RunHold.await(
                file,
                () -> {
                    if (looks.incrementAndGet() == 3) {
                        assertThat(file.toFile().delete()).isTrue();
                    }
                },
                told::add);

        assertThat(looks).hasValue(3);
        assertThat(told).containsExactly("Held until " + file + " is gone");
    }

    @Test
    void goesOnAtOnceWithoutTheFile() throws Exception {
        RunHold.await(
                folder.resolve("hold"),
                () -> {
                    throw new AssertionError("It waited");
                },
                told::add);

        assertThat(told).isEmpty();
    }
}
