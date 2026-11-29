package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** The lock of one project's clones, as two stores of one project in one process take it. */
class FileProjectLockTest {

    /** Each call on a thread of its own that never keeps the test's process alive. */
    private static final Executor DAEMON =
            run -> {
                final Thread thread = new Thread(run, "lock-taker");
                thread.setDaemon(true);
                thread.start();
            };

    @TempDir Path dir;

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void theLockTakesTheSystemAsTheHostSystemTellsItWhateverTheSystemsNameSays() {
        // Harm: the lock is taken one way while the account's files are checked another, since
        // two readers judge the system apart.
        final boolean linux = HostSystem.LINUX;
        final boolean windows = HostSystem.WINDOWS;
        final String name = System.getProperty("os.name");
        System.setProperty("os.name", windows ? "Linux" : "Windows 11");
        try {
            final FileProjectLock.Platform told =
                    linux
                            ? FileProjectLock.Platform.LINUX
                            : windows
                                    ? FileProjectLock.Platform.WINDOWS
                                    : FileProjectLock.Platform.OTHER;
            assertThat(
                            List.of(
                                    FileProjectLock.Platform.current(),
                                    FileProjectLock.Platform.CURRENT))
                    .as("told now and as the lock keeps it")
                    .containsExactly(told, told);
        } finally {
            System.setProperty("os.name", name);
        }
    }

    @Test
    @Tag("linux")
    @EnabledOnOs(OS.LINUX)
    void aPipeInPlaceOfTheLockFileIsRefusedAtOnceAndNeverWaitedOn() throws Exception {
        // Harm: a named pipe put where the lock file belongs blocks its open until a reader comes,
        // past every bound, and with it every save of the project.
        final Path lock = dir.resolve("lock");
        assertThat(new ProcessBuilder("mkfifo", lock.toString()).start().waitFor())
                .as("the pipe is made")
                .isZero();
        final CompletableFuture<Throwable> bounded =
                CompletableFuture.supplyAsync(
                        () ->
                                refusal(
                                        () ->
                                                new FileProjectLock(dir)
                                                        .acquire(Duration.ofSeconds(1))),
                        DAEMON);
        try {
            assertThat(bounded.get(5, TimeUnit.SECONDS))
                    .as("the bounded wait is refused, not left waiting on the pipe")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("is not a regular file");
            assertThat(
                            CompletableFuture.supplyAsync(
                                            () -> refusal(() -> new FileProjectLock(dir).acquire()),
                                            DAEMON)
                                    .get(5, TimeUnit.SECONDS))
                    .as("the wait without bound is refused as well")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("is not a regular file");
        } finally {
            if (!bounded.isDone()) {
                // The writer hung on the pipe is let go by a reader that comes and goes.
                try (FileChannel reader = FileChannel.open(lock, StandardOpenOption.READ)) {
                    bounded.get(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    private static Throwable refusal(final Callable<?> taking) {
        try {
            return new AssertionError("taken: " + taking.call());
        } catch (final Exception e) {
            return e;
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void theLockFileIsTheAccountsAlone() throws Exception {
        // Harm: the lock file takes the account's umask and is readable or writable by others.
        try (ProjectLock.Held held = new FileProjectLock(dir).acquire()) {
            assertThat(
                            java.nio.file.attribute.PosixFilePermissions.toString(
                                    java.nio.file.Files.getPosixFilePermissions(
                                            dir.resolve("lock"))))
                    .as("owner-only, whatever the umask")
                    .isEqualTo("rw-------");
        }
    }

    @Test
    void aSecondLockOnTheSameProjectWaitsInsteadOfFailingAndTheProjectStaysUsable()
            throws Exception {
        // A replaced store and its successor meet on one directory; a throw there left the project
        // locked for good.
        final FileProjectLock first = new FileProjectLock(dir);
        final FileProjectLock second = new FileProjectLock(dir);
        final CompletableFuture<Void> waiting;
        try (ProjectLock.Held held = first.acquire()) {
            waiting =
                    CompletableFuture.runAsync(
                            () -> {
                                try (ProjectLock.Held other = second.acquire()) {
                                    // held and released
                                }
                            });
            Thread.sleep(300);
            assertThat(waiting.isDone())
                    .as("the second lock waits while the first is held")
                    .isFalse();
        }
        waiting.get(5, TimeUnit.SECONDS);
        final CompletableFuture<Void> again =
                CompletableFuture.runAsync(
                        () -> {
                            try (ProjectLock.Held held = first.acquire()) {
                                // held and released
                            }
                        });
        again.get(5, TimeUnit.SECONDS);
        assertThat(again.isCompletedExceptionally())
                .as("the project can be locked again afterwards")
                .isFalse();
    }

    @Test
    void aBoundedWaitGivesUpWhileAnotherProcessHoldsTheProjectAndTakesItOnceFree()
            throws Exception {
        // A save waiting without bound on a hung fetch would hang the window's call with it.
        heldElsewhere(ProjectLockHolder.class);
    }

    @Test
    void aLockJavasOwnFileLockHoldsKeepsTheProjectToItsHolder() throws Exception {
        // Harm: a planner that locks as Java's own file lock does and one that does not both take
        // the project at once, and one's save is lost under the other's.
        heldElsewhere(ChannelLockHolder.class);
    }

    private void heldElsewhere(final Class<?> holder) throws Exception {
        final Process other =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "-cp",
                                System.getProperty("java.class.path"),
                                holder.getName(),
                                dir.toString())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        try {
            final java.io.BufferedReader said =
                    new java.io.BufferedReader(
                            new java.io.InputStreamReader(
                                    other.getInputStream(),
                                    java.nio.charset.StandardCharsets.UTF_8));
            assertThat(said.readLine()).as("the other process holds the lock").isEqualTo("held");
            final FileProjectLock lock = new FileProjectLock(dir);
            final long start = System.nanoTime();
            final java.util.Optional<ProjectLock.Held> waited =
                    CompletableFuture.supplyAsync(
                                    () -> lock.acquire(java.time.Duration.ofMillis(300)))
                            .get(5, TimeUnit.SECONDS);
            assertThat(waited).as("not taken while held").isEmpty();
            assertThat(System.nanoTime() - start)
                    .as("given up after about the bound")
                    .isLessThan(TimeUnit.SECONDS.toNanos(3));
            other.getOutputStream().close();
            assertThat(other.waitFor(5, TimeUnit.SECONDS)).as("the other process let go").isTrue();
            final java.util.Optional<ProjectLock.Held> taken =
                    lock.acquire(java.time.Duration.ofSeconds(2));
            assertThat(taken).as("taken once free").isPresent();
            taken.get().close();
        } finally {
            other.destroyForcibly();
        }
    }

    @Test
    @Tag("linux")
    @EnabledOnOs(OS.LINUX)
    void aHolderInThisProcessIsNamedAsThisPlannerAndItsFileNamesTheProcessWhileHeld()
            throws Exception {
        // Harm: a wait for the lock says nothing of who holds it, so the person cannot tell a
        // save of this planner from another planner process.
        final FileProjectLock lock = new FileProjectLock(dir);
        final ProjectLock.Held held = lock.acquire();
        try {
            assertThat(Files.readString(dir.resolve("lock.holder")))
                    .as("the file names this process")
                    .isEqualTo(Long.toString(ProcessHandle.current().pid()));
            assertThat(
                            CompletableFuture.supplyAsync(() -> lock.holder(), DAEMON)
                                    .get(5, TimeUnit.SECONDS))
                    .as("asked from another thread")
                    .hasValue("this planner");
        } finally {
            held.close();
        }
        assertThat(dir.resolve("lock.holder")).as("the name goes with the hold").doesNotExist();
    }

    @Test
    void aHolderFileNamingAProcessIsReadWhenNoThreadOfThisOneHoldsTheLock() throws Exception {
        // Harm: another planner process holds the lock and the wait says only that it waits.
        Files.writeString(dir.resolve("lock.holder"), "4242");

        assertThat(new FileProjectLock(dir).holder()).hasValue("process 4242");
    }

    @Test
    @Tag("linux")
    @EnabledOnOs(OS.LINUX)
    void aLinkOrAMalformedFileInTheHolderFilesPlaceIsNotFollowedOrTold() throws Exception {
        // Harm: another account's file, or a path, read through a link and told to the person.
        final Path elsewhere = Files.writeString(dir.resolve("elsewhere"), "4242");
        Files.createSymbolicLink(dir.resolve("lock.holder"), elsewhere);
        assertThat(new FileProjectLock(dir).holder()).as("a link").hasValue("another process");

        Files.delete(dir.resolve("lock.holder"));
        Files.writeString(dir.resolve("lock.holder"), "/etc/passwd");
        assertThat(new FileProjectLock(dir).holder()).as("a path").hasValue("another process");

        Files.delete(dir.resolve("lock.holder"));
        assertThat(new FileProjectLock(dir).holder()).as("no file").hasValue("another process");
    }

    private Path holderFile() {
        return dir.resolve("lock.holder");
    }

    private static String pid() {
        return Long.toString(ProcessHandle.current().pid());
    }

    @Test
    @Tag("linux")
    @EnabledOnOs(OS.LINUX)
    void aPipeInThePlaceOfTheHolderFileDoesNotBlockTheLock() throws Exception {
        // Harm: opening a named pipe for writing blocks until a reader comes, past every bound,
        // and with it every save of the project.
        assertThat(new ProcessBuilder("mkfifo", holderFile().toString()).start().waitFor())
                .as("the pipe is made")
                .isZero();

        final boolean regular =
                CompletableFuture.supplyAsync(
                                () -> {
                                    // Taken and let go on this thread: a lock is released by its
                                    // taker.
                                    final java.util.Optional<ProjectLock.Held> taken =
                                            new FileProjectLock(dir).acquire(Duration.ofSeconds(2));
                                    if (taken.isEmpty()) {
                                        return false;
                                    }
                                    try {
                                        return Files.isRegularFile(
                                                holderFile(),
                                                java.nio.file.LinkOption.NOFOLLOW_LINKS);
                                    } finally {
                                        taken.get().close();
                                    }
                                },
                                DAEMON)
                        .get(5, TimeUnit.SECONDS);

        assertThat(regular).as("taken at once, the pipe replaced by the holder's file").isTrue();
    }

    @Test
    @Tag("linux")
    @EnabledOnOs(OS.LINUX)
    void aLinkInThePlaceOfTheHolderFileIsReplacedAndItsTargetLeftAlone() throws Exception {
        // Harm: the holder's name is written through a link into a file the link was put to reach.
        final Path elsewhere = Files.writeString(dir.resolve("elsewhere"), "keep");
        Files.createSymbolicLink(holderFile(), elsewhere);

        try (var ignored = new FileProjectLock(dir).acquire()) {
            assertThat(Files.isSymbolicLink(holderFile())).as("no link stands").isFalse();
            assertThat(Files.readString(holderFile())).as("the holder's name").isEqualTo(pid());
        }

        assertThat(Files.readString(elsewhere)).as("the target").isEqualTo("keep");
    }

    @Test
    void aHardLinkInThePlaceOfTheHolderFileIsReplacedAndItsTargetLeftAlone() throws Exception {
        // Harm: a second name for another file is truncated and written through, so that file is
        // lost.
        final Path elsewhere = Files.writeString(dir.resolve("elsewhere"), "keep");
        Files.createLink(holderFile(), elsewhere);

        try (var ignored = new FileProjectLock(dir).acquire()) {
            assertThat(Files.readString(holderFile())).as("the holder's name").isEqualTo(pid());
        }

        assertThat(Files.readString(elsewhere)).as("the target").isEqualTo("keep");
    }

    @Test
    void aHolderFileThatCannotBeReplacedDoesNotFailTheLockAndLeavesNothingBehind()
            throws Exception {
        // Harm: a courtesy file stops a save, or its temporary file is left in the cache folder.
        Files.createDirectory(holderFile());
        Files.writeString(holderFile().resolve("inside"), "x");

        try (var ignored = new FileProjectLock(dir).acquire()) {
            assertThat(Files.isDirectory(holderFile())).as("left as it was").isTrue();
        }

        try (var names = Files.list(dir)) {
            assertThat(names.map(path -> path.getFileName().toString()).sorted().toList())
                    .as("no temporary file")
                    .containsExactly("lock", "lock.holder");
        }
    }

    @Test
    void aHolderFileWithTwoLinesOrTooManyBytesIsAnotherProcess() throws Exception {
        // Harm: a file that is no process id, or one so long that reading it is a cost, is told as
        // a process.
        Files.writeString(holderFile(), "12\n34");
        assertThat(new FileProjectLock(dir).holder()).as("two lines").hasValue("another process");

        Files.writeString(holderFile(), "1".repeat(65));
        assertThat(new FileProjectLock(dir).holder()).as("too long").hasValue("another process");

        Files.writeString(holderFile(), "1234\n");
        assertThat(new FileProjectLock(dir).holder()).as("one line").hasValue("process 1234");
    }

    @Test
    void aThreadWaitingBehindAnotherProcessIsNotTheHolderOfThisPlanner() throws Exception {
        // Harm: a save waiting for another planner process is told to the person as held by this
        // planner, which has nothing to wait for it to finish.
        final Process other =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "-cp",
                                System.getProperty("java.class.path"),
                                ChannelLockHolder.class.getName(),
                                dir.toString())
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        try {
            final java.io.BufferedReader said =
                    new java.io.BufferedReader(
                            new java.io.InputStreamReader(
                                    other.getInputStream(),
                                    java.nio.charset.StandardCharsets.UTF_8));
            assertThat(said.readLine()).as("the other process holds the lock").isEqualTo("held");
            final FileProjectLock lock = new FileProjectLock(dir);
            final java.util.concurrent.CountDownLatch taken =
                    new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch release =
                    new java.util.concurrent.CountDownLatch(1);
            final CompletableFuture<Boolean> waiting =
                    CompletableFuture.supplyAsync(
                            () -> {
                                final java.util.Optional<ProjectLock.Held> held =
                                        lock.acquire(Duration.ofSeconds(20));
                                if (held.isEmpty()) {
                                    return false;
                                }
                                try {
                                    taken.countDown();
                                    release.await();
                                    return true;
                                } catch (final InterruptedException e) {
                                    return false;
                                } finally {
                                    held.get().close();
                                }
                            },
                            DAEMON);
            Thread.sleep(500);

            assertThat(lock.holder()).as("asked while it waits").hasValue("another process");

            other.getOutputStream().close();
            assertThat(taken.await(10, TimeUnit.SECONDS)).as("taken once free").isTrue();
            assertThat(lock.holder())
                    .as("held by a thread of this process")
                    .hasValue("this planner");
            release.countDown();
            assertThat(waiting.get(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            other.destroyForcibly();
        }
    }
}
