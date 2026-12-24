package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/**
 * The files on their way between a caller and a tracker, in a folder of the account's alone: each
 * is lent for one call and removed at its end, and only a few are under way at once, since the
 * runtime directory usually lies in memory.
 */
final class TransferFolder {

    /** The most files under way at once, those attached and those fetched together. */
    static final int MOST = 4;

    /** The folder's name below the sockets' folder. */
    static final String DIRECTORY = "transfers";

    private final Path directory;

    private final PrivateFiles files;

    private final Semaphore free = new Semaphore(MOST);

    private TransferFolder(final Path directory, final PrivateFiles files) {
        this.directory = directory;
        this.files = files;
    }

    /**
     * Makes or checks the folder and removes what a dead planner left in it; only while the
     * sockets' lock is held, so no other planner has a file under way there.
     *
     * @param sockets the sockets' folder
     * @param files the platform's private files
     * @return the folder, empty
     * @throws IOException when it cannot be emptied
     */
    static TransferFolder open(final Path sockets, final PrivateFiles files) throws IOException {
        final Path directory =
                files.directories(sockets, false, PrivateFiles.Kind.RUNTIME, List.of(DIRECTORY));
        final List<Path> left;
        try (Stream<Path> found = Files.walk(directory)) {
            left = found.sorted(Comparator.reverseOrder()).toList();
        }
        for (final Path each : left) {
            if (!each.equals(directory)) {
                Files.delete(each);
            }
        }
        return new TransferFolder(directory, files);
    }

    /**
     * Lends a file for one call.
     *
     * @return the file, which does not exist yet; to be closed at the call's end
     * @throws Refusal {@code Busy} while as many are under way as may be
     */
    Transfer lend() {
        if (!free.tryAcquire()) {
            throw new Refusal(
                    "Busy",
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "The planner has as many attachments under way as it may at once; try again.",
                    Map.of("repository", ""));
        }
        return new Transfer(directory.resolve(UUID.randomUUID().toString()));
    }

    /** One file lent for one call. */
    final class Transfer implements AutoCloseable {

        private final Path path;

        private final AtomicBoolean closed = new AtomicBoolean();

        private Transfer(final Path path) {
            this.path = path;
        }

        /**
         * Where the file is, or is to be made.
         *
         * @return its path, with a generated name
         */
        Path path() {
            return path;
        }

        /**
         * Makes the file, for the account alone.
         *
         * @return what writes it, to be closed before the file is read
         * @throws IOException when it cannot be made, or was made before
         */
        OutputStream create() throws IOException {
            return Channels.newOutputStream(
                    FileChannel.open(
                            path,
                            Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                            files.ownerOnlyFile()));
        }

        /** Removes the file, if one was made, and lets another call have its place. */
        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                Files.deleteIfExists(path);
            } catch (final IOException left) {
                // The call is answered already; the next start empties the folder.
                // Its logger is made here, since a start opens the folder before it may log.
                LoggerFactory.getLogger(TransferFolder.class)
                        .error(
                                "A file in transfer was not removed: {}",
                                LogText.of(left.toString()));
            } finally {
                free.release();
            }
        }
    }
}
