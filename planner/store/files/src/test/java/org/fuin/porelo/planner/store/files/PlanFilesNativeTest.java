package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.store.PlanStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The plan's files written, forced, cut back and read again through the system's own calls, in a
 * native image by {@code -Pnative} as in the JVM.
 */
class PlanFilesNativeTest {

    @TempDir Path directory;

    // Prevents a native planner from failing to force or reopen its plan's log for want of a
    // registration, and measures what a forced append costs.
    @Test
    @EnabledOnOs(OS.LINUX)
    void appendsForcesCutsBackAndReadsThePlansFilesAgain() throws Exception {
        final PrivateFiles files = PrivateFiles.ofSystem();
        final FilePlanStore store = new FilePlanStore(directory, files);
        store.open();
        final long started = System.nanoTime();
        for (long revision = 1; revision <= 50; revision++) {
            store.append(
                    List.of(
                            new PlanStore.Line(
                                    revision, "{\"revision\":" + revision + ",\"marker\":1}")));
        }
        final long perAppend = (System.nanoTime() - started) / 50 / 1000;
        System.out.println("A forced append of one event took " + perAppend + " microseconds");
        store.replacePlan("{\"taken\":50}".getBytes(StandardCharsets.UTF_8));

        final Path segment = directory.resolve("events-00000000000000000001.jsonl");
        assertThat(Files.getPosixFilePermissions(segment))
                .as("the log is the account's alone")
                .isEqualTo(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        Files.writeString(
                segment,
                "{\"revision\":51,\"half",
                StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);

        final PlanStore.Opened opened = new FilePlanStore(directory, files).open();
        assertThat(opened.last()).as("the half line is cut back").isEqualTo(50);
        assertThat(new String(opened.plan(), StandardCharsets.UTF_8))
                .as("the plan's file as written")
                .isEqualTo("{\"taken\":50}");
        final List<Long> read = new ArrayList<>();
        final FilePlanStore again = new FilePlanStore(directory, files);
        again.open();
        again.read(1, 1 << 20).lines().forEach(line -> read.add(line.revision()));
        assertThat(read).as("every event read again").hasSize(50).startsWith(1L).endsWith(50L);
    }
}
