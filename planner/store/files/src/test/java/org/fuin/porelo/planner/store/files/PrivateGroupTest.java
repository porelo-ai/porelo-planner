package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Who gets in through a path's group, by the account files and the path's own access list. */
class PrivateGroupTest {

    @TempDir Path directory;

    @Test
    void aGroupIsPrivateOnlyWithNoOtherAccountInIt() {
        // Harm: a folder another account may write through a group taken for the account's own.
        final List<String> passwd =
                List.of("root:x:0:0::/root:/bin/sh", "person:x:1000:1000::/nonexistent:/bin/sh");
        final List<String> group = List.of("root:x:0:", "person:x:1000:");
        assertThat(PrivateGroup.holds(1000, 1000, passwd, group))
                .as("the person's own group, nobody else in it")
                .isTrue();
        assertThat(
                        PrivateGroup.holds(
                                1000,
                                1000,
                                List.of(
                                        passwd.get(0),
                                        passwd.get(1),
                                        "other:x:1001:1000::/:/bin/sh"),
                                group))
                .as("another account has it as its primary group")
                .isFalse();
        assertThat(
                        PrivateGroup.holds(
                                1000, 1000, passwd, List.of("root:x:0:", "person:x:1000:other")))
                .as("another account is a member")
                .isFalse();
        assertThat(PrivateGroup.holds(1000, 1000, passwd, List.of("root:x:0:")))
                .as("a group the account files do not name")
                .isFalse();
        assertThat(
                        PrivateGroup.holds(
                                1000,
                                1000,
                                passwd,
                                List.of("person:x:1000:", "shared:x:1000:other")))
                .as("a second line of the same group names a member")
                .isFalse();
        assertThat(
                        PrivateGroup.holds(
                                1001, 1000, passwd, List.of("person:x:1000:", "spare:x:1001:")))
                .as("an empty group that is not the account's primary one, as after newgrp")
                .isFalse();
        assertThat(
                        PrivateGroup.holds(
                                1000, 1000, passwd, List.of("root:x:0:", "person:x:1000:person")))
                .as("the account itself named as the only member")
                .isTrue();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aFolderWhoseAccessListLetsSomebodyElseInIsNotTheAccountsAlone() throws Exception {
        // Harm: a folder another account may write through an access list taken for the account's
        // own, since the mode shows the list's mask where the group's bits stand.
        assertThat(LinuxFiles.hasAccessList(directory)).as("a folder without a list").isFalse();
        Assumptions.assumeTrue(
                Files.isExecutable(Path.of("/usr/bin/setfacl")), "setfacl is not installed");
        final int set =
                new ProcessBuilder("/usr/bin/setfacl", "-m", "u:65534:rwx", directory.toString())
                        .inheritIO()
                        .start()
                        .waitFor();
        Assumptions.assumeTrue(set == 0, "this file system takes no access list");
        assertThat(PrivateGroup.holds(directory)).as("a list names another account").isFalse();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void aPathThatCannotBeAskedIsNotTold() {
        // Harm: a folder whose access list cannot be read taken for one without a list.
        assertThatThrownBy(() -> PrivateGroup.holds(directory.resolve("missing")))
                .as("a path that is not there")
                .isInstanceOf(IOException.class);
    }
}
