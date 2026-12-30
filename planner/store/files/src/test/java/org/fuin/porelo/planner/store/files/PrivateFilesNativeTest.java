package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The private files read and the project locked through the system's own calls in a native image
 * that holds no metadata but the jars' own, run by {@code -Pnative}.
 */
class PrivateFilesNativeTest {

    @TempDir Path directory;

    // Prevents a native planner on Linux from failing to read its own item files, or from reading
    // one that has a second name, for want of a downcall's registration.
    @Test
    @EnabledOnOs(OS.LINUX)
    void readsAnOwnFileAndRefusesOneWithASecondNameOnLinux() throws Exception {
        final PrivateFiles files = PrivateFiles.ofSystem();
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

    // Prevents a native planner from ending at its start, or refusing the person's own folder, for
    // want of the registration of the call that reads an access list.
    @Test
    @EnabledOnOs(OS.LINUX)
    void asksAFolderForItsAccessListOnLinux() throws Exception {
        assertThat(LinuxFiles.hasAccessList(directory)).as("a folder without a list").isFalse();
    }
}
