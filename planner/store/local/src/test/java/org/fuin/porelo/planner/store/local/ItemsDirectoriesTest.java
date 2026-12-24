package org.fuin.porelo.planner.store.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.ItemsDirectoryShape;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.files.DiskForce;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs(OS.LINUX)
class ItemsDirectoriesTest {

    @TempDir Path temp;

    private ItemsDirectories directories() {
        return directories(new DiskForce());
    }

    private ItemsDirectories directories(final DiskForce force) {
        final Map<String, String> environment =
                Map.of("HOME", temp.toString(), "XDG_STATE_HOME", temp.resolve("state").toString());
        return new ItemsDirectories(PrivateFiles.ofSystem(), environment, "", force);
    }

    private Path kept() {
        return temp.resolve("state/porelo-planner/planning/" + ItemsDirectories.FILE);
    }

    private Path own(final String name) throws Exception {
        return Files.createDirectory(
                temp.resolve(name),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static String refusedDirectory(final Throwable e) {
        return String.valueOf(((StoreException.ItemsDirectoryRefused) e).directory());
    }

    @Test
    void aChoiceIsKeptAcrossARestartAsTheAccountsAloneAndDroppedForTheDefault() throws Exception {
        // Harm: the choice is lost at the next start, or other accounts may read or change it.
        final Path own = own("own");
        assertThat(directories().kept("planning")).isEqualTo(new ItemsDirectories.Default());

        directories().keep("planning", own);

        assertThat(directories().kept("planning"))
                .as("a new instance reads it back")
                .isEqualTo(new ItemsDirectories.Chosen(own));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(kept())))
                .as("the kept file is the account's alone")
                .isEqualTo("rw-------");
        try (var listed = Files.list(kept().getParent())) {
            assertThat(listed.map(p -> p.getFileName().toString()).toList())
                    .as("no written file is left beside it")
                    .containsExactly(ItemsDirectories.FILE);
        }

        directories().keep("planning", null);

        assertThat(directories().kept("planning"))
                .as("null goes back to the default")
                .isEqualTo(new ItemsDirectories.Default());
    }

    @Test
    void aChoiceIsForcedBeforeItsMoveAndItsDirectoryAfterTheMoveAndTheRemoval() throws Exception {
        // Harm: a power cut loses the choice answered as kept, or leaves it empty, so the items are
        // looked for in another directory.
        final Path own = own("own");
        final List<String> steps = new ArrayList<>();
        final ItemsDirectories directories =
                directories(
                        new DiskForce() {
                            @Override
                            public void file(final Path file) throws IOException {
                                steps.add(
                                        (Files.readString(file).contains(own.toString())
                                                        ? "whole file"
                                                        : "part of a file")
                                                + (Files.exists(kept())
                                                        ? ", moved"
                                                        : ", not moved"));
                                super.file(file);
                            }

                            @Override
                            public void directory(final Path directory) throws IOException {
                                assertThat(directory)
                                        .as("the directory forced")
                                        .isEqualTo(kept().getParent());
                                steps.add(
                                        "directory"
                                                + (Files.exists(kept())
                                                        ? ", choice there"
                                                        : ", choice gone"));
                                super.directory(directory);
                            }
                        });

        directories.keep("planning", own);
        directories.keep("planning", null);

        assertThat(steps)
                .as("the steps to the disk")
                .containsExactly(
                        "whole file, not moved",
                        "directory, choice there",
                        "directory, choice gone");
    }

    @Test
    void aChoiceThatCannotBeForcedIsNotKeptAndOneThatStandsIsToldApart() throws Exception {
        // Harm: a choice that stands is told as not kept, so the store goes on in another
        // directory than the one read at the next start.
        final Path first = own("first");
        final Path second = own("second");
        directories().keep("planning", first);

        assertThatThrownBy(
                        () ->
                                directories(
                                                new DiskForce() {
                                                    @Override
                                                    public void file(final Path file)
                                                            throws IOException {
                                                        throw new IOException("no file");
                                                    }
                                                })
                                        .keep("planning", second))
                .as("a file not forced")
                .isInstanceOf(java.io.UncheckedIOException.class)
                .isNotInstanceOf(ItemsDirectories.NotForced.class);
        assertThat(directories().kept("planning"))
                .as("the choice before stands")
                .isEqualTo(new ItemsDirectories.Chosen(first));
        try (var listed = Files.list(kept().getParent())) {
            assertThat(listed.map(p -> p.getFileName().toString()).toList())
                    .as("no written file is left beside it")
                    .containsExactly(ItemsDirectories.FILE);
        }

        assertThatThrownBy(
                        () ->
                                directories(
                                                new DiskForce() {
                                                    @Override
                                                    public void directory(final Path directory)
                                                            throws IOException {
                                                        throw new IOException("no directory");
                                                    }
                                                })
                                        .keep("planning", second))
                .as("a directory not forced")
                .isInstanceOf(ItemsDirectories.NotForced.class);
        assertThat(directories().kept("planning"))
                .as("the new choice stands")
                .isEqualTo(new ItemsDirectories.Chosen(second));
    }

    @Test
    void aKeptChoiceThePlannerDidNotWriteIsUnusable() throws Exception {
        // Harm: a damaged or planted state file points the store at a directory nobody chose.
        directories().keep("planning", own("own"));
        for (final String text :
                new String[] {
                    "{",
                    "[]",
                    "{\"directory\":1}",
                    "{\"directory\":\"relative\"}",
                    "{\"directory\":\"/a/../b\"}",
                    "{\"directory\":\"/a\",\"more\":1}",
                    "{\"directory\":\"/" + "a".repeat(ItemsDirectories.MOST_BYTES) + "\"}"
                }) {
            Files.writeString(kept(), text);
            assertThat(directories().kept("planning"))
                    .as(text.length() > 40 ? "too long" : text)
                    .isInstanceOf(ItemsDirectories.Unusable.class);
        }
        Files.setPosixFilePermissions(kept(), PosixFilePermissions.fromString("rw-rw-rw-"));
        Files.writeString(kept(), "{\"directory\":\"" + temp + "\"}");
        assertThat(directories().kept("planning"))
                .as("a kept file others may write")
                .isInstanceOf(ItemsDirectories.Unusable.class);
    }

    @Test
    void aDirectoryThatCannotBeUsedIsRefusedNamingItInAFixedPhraseAndIsNeverMade()
            throws Exception {
        // Harm: items are kept through a link, open to others, or in a directory made by a typo;
        // or the refusal repeats the system's words or a link's target.
        final Path own = own("own");
        final Path missing = temp.resolve("missing");
        final Path link = Files.createSymbolicLink(temp.resolve("link"), own);
        final Path throughLink = link.resolve("below");
        Files.createDirectory(
                own.resolve("below"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final Path file = Files.createFile(temp.resolve("file"));
        final Path open =
                Files.createDirectory(
                        temp.resolve("open"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwxr-x---")));
        final Path underOpen =
                Files.createDirectory(
                        open.resolve("below"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxrwxrwx"));

        assertThat(directories().checked(own.toString())).isEqualTo(own);
        final Map<Path, String> refusals =
                Map.of(
                        missing,
                        ItemsDirectories.MISSING,
                        missing.resolve("deeper"),
                        ItemsDirectories.MISSING,
                        link,
                        ItemsDirectories.LINK,
                        throughLink,
                        ItemsDirectories.LINK,
                        file,
                        ItemsDirectories.NOT_A_DIRECTORY,
                        open,
                        ItemsDirectories.NOT_OWN,
                        underOpen,
                        ItemsDirectories.NOT_OWN);
        refusals.forEach(
                (refused, phrase) ->
                        assertThatThrownBy(() -> directories().checked(refused.toString()))
                                .as(temp.relativize(refused).toString())
                                .isInstanceOf(StoreException.ItemsDirectoryRefused.class)
                                .hasMessage(phrase)
                                .satisfies(
                                        e ->
                                                assertThat(refusedDirectory(e))
                                                        .isEqualTo(refused.toString())));
        assertThat(missing).as("it is not made").doesNotExist();
    }

    @Test
    void textOutsideTheRuleIsRefusedNamingNone() {
        // Harm: a malformed path is echoed back to the window, taken in another form, or shown
        // with characters that hide what it names.
        final String longest = "/" + "a".repeat(ItemsDirectoryShape.MOST_PATH_BYTES - 1);
        assertThat(ItemsDirectoryShape.shapeFault(longest)).as("4095 bytes").isNull();
        assertThat(ItemsDirectoryShape.shapeFault("/")).as("the root").isNull();
        assertThat(ItemsDirectoryShape.shapeFault("/a b/\u00e4"))
                .as("inner space, umlaut")
                .isNull();
        final Map<String, String> refusals = new java.util.LinkedHashMap<>();
        refusals.put(longest + "a", ItemsDirectoryShape.TOO_LONG);
        refusals.put("/" + "\u00e4".repeat(2048), ItemsDirectoryShape.TOO_LONG);
        for (final String text :
                List.of(
                        "",
                        "relative/dir",
                        "/a/../b",
                        "/a/./b",
                        "/a/..",
                        "/a//b",
                        "//a",
                        "/a/",
                        " /a",
                        "/a ",
                        "/a\u00a0",
                        "/a\tb",
                        "/a\nb",
                        "/a\u0000b",
                        "/a\u007fb",
                        "/a\u0085b",
                        "/a\u009bb",
                        "/a\u2028b",
                        "/a\u2029b",
                        "/a\u202eb",
                        "/a\u2066b",
                        "/a\ud800b",
                        "/a\udc00")) {
            refusals.put(text, ItemsDirectoryShape.NOT_NORMAL);
        }
        refusals.forEach(
                (text, phrase) ->
                        assertThatThrownBy(() -> directories().checked(text))
                                .as(text.length() > 40 ? "too long" : text)
                                .isInstanceOf(StoreException.ItemsDirectoryRefused.class)
                                .hasMessage(phrase)
                                .satisfies(e -> assertThat(refusedDirectory(e)).isEqualTo("null")));
    }
}
