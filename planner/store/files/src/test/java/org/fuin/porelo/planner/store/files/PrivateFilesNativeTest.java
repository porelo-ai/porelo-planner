package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The private files read and the project locked through the system's own calls in a native image
 * that holds no metadata but the jars' own, run by {@code -Pnative}: Linux's C library on Linux,
 * Windows' own calls on the Windows job.
 */
class PrivateFilesNativeTest {

    @TempDir Path directory;

    // Prevents a native planner on Linux from failing to read its own item files, or from reading
    // one that has a second name, for want of a downcall's registration.
    @Test
    @EnabledOnOs(OS.LINUX)
    void readsAnOwnFileAndRefusesOneWithASecondNameOnLinux() throws Exception {
        final PrivateFiles files = PrivateFiles.of(Map.of());
        final Path item = directory.resolve("item.json");
        Files.writeString(item, "{\"marker\":1}", StandardCharsets.UTF_8);

        assertThat(new String(files.readItemFile(item, 64), StandardCharsets.UTF_8))
                .as("the file's bytes read on its open descriptor")
                .isEqualTo("{\"marker\":1}");

        Files.createLink(directory.resolve("second.json"), item);
        assertThatThrownBy(() -> files.readItemFile(item, 64))
                .as("a file with a second name is refused")
                .isInstanceOf(IllegalStateException.class);
    }

    // Prevents a native planner on Windows from failing to read its own item files or to lock its
    // project, for want of a downcall's registration; only the Windows job can show it.
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void readsAnOwnFileAndLocksTheProjectOnWindows() throws Exception {
        final PrivateFiles files = PrivateFiles.of(System.getenv());
        final Path item = Files.writeString(directory.resolve("item.json"), "{\"marker\":1}");

        assertThat(new String(files.readItemFile(item, 64), StandardCharsets.UTF_8))
                .as("the file's bytes read on its open handle")
                .isEqualTo("{\"marker\":1}");

        final Optional<ProjectLock.Held> held =
                new FileProjectLock(directory).acquire(Duration.ofSeconds(5));
        assertThat(held).as("the project's lock is taken").isPresent();
        held.orElseThrow().close();
    }
}
