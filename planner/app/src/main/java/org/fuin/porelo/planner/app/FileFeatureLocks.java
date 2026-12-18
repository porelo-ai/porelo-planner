package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.fuin.porelo.planner.core.features.FeatureLocks;
import org.fuin.porelo.planner.store.files.FeatureLockFile;
import org.fuin.porelo.planner.store.git.LogText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The feature locks as Porelo defines them: a shared lock on the feature's lock file, and beside it
 * a record every account can read that says who holds the feature and why.
 */
final class FileFeatureLocks implements FeatureLocks {

    /** Where the computer's features have their lock files. */
    static final Path DIRECTORY = Path.of("/run/porelo-features");

    private static final Logger LOG = LoggerFactory.getLogger(FileFeatureLocks.class);

    /** The holder's name in each record. */
    private static final String HOLDER = "porelo-planner";

    /** The most characters of a record's reason. */
    private static final int MOST_WHY = 200;

    /** The most bytes of a record. */
    private static final int MOST_RECORD = 4096;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Path directory;

    /**
     * @param directory where the lock files and the records lie
     */
    FileFeatureLocks(final Path directory) {
        this.directory = directory;
    }

    @Override
    public Outcome hold(final Feature feature, final String why) {
        final FeatureLockFile lock;
        try {
            switch (FeatureLockFile.share(directory.resolve(feature.id() + ".lock"))) {
                case FeatureLockFile.Missing none -> {
                    return new NotInstalled();
                }
                case FeatureLockFile.Refused removal -> {
                    return new BeingTakenOut();
                }
                case FeatureLockFile.Locked held -> lock = held.lock();
            }
        } catch (final IOException | RuntimeException unknown) {
            return cannot(feature, "its lock cannot be taken", unknown);
        }
        try {
            final Record record = new Record(directory, feature);
            record.write(why);
            return new Held(new FileHold(lock, record));
        } catch (final IOException | RuntimeException unwritten) {
            closed(feature, lock);
            return cannot(feature, "its record cannot be written", unwritten);
        }
    }

    private static CannotCheck cannot(
            final Feature feature, final String what, final Exception failed) {
        return new CannotCheck("The feature " + feature.id() + ": " + what + ": " + failed);
    }

    private static void closed(final Feature feature, final FeatureLockFile lock) {
        try {
            lock.close();
        } catch (final IOException | RuntimeException failed) {
            LOG.warn(
                    "The lock of the feature {} was not closed: {}",
                    feature.id(),
                    LogText.of(failed.toString()));
        }
    }

    /** The lock with its record; the lock alone decides, so a failure of the record is logged. */
    private record FileHold(FeatureLockFile lock, Record record) implements Hold {

        @Override
        public void why(final String why) {
            try {
                record.write(why);
            } catch (final IOException | RuntimeException failed) {
                told(failed);
            }
        }

        @Override
        public void close() {
            try {
                Files.deleteIfExists(record.file);
            } catch (final IOException | RuntimeException failed) {
                told(failed);
            } finally {
                closed(record.feature, lock);
            }
        }

        private void told(final Exception failed) {
            LOG.warn(
                    "The record of the held feature {} was not brought up to date: {}",
                    record.feature.id(),
                    LogText.of(failed.toString()));
        }
    }

    /** This process's record of one feature, its name the same as long as the feature is held. */
    private static final class Record {

        private final Feature feature;

        private final Path file;

        private final String user = System.getProperty("user.name");

        private final long pid = ProcessHandle.current().pid();

        private final long start = started(pid);

        private final String since = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();

        Record(final Path directory, final Feature feature) throws IOException {
            this.feature = feature;
            this.file =
                    directory
                            .resolve(feature.id() + ".d")
                            .resolve(user + "-" + pid + "-" + start + ".json");
        }

        /** Puts the record in place whole, so no reader meets half of it. */
        void write(final String why) throws IOException {
            if (why.length() > MOST_WHY || why.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("A record's reason is one short line");
            }
            final ObjectNode node = JSON.createObjectNode();
            node.put("version", 1);
            node.put("feature", feature.id());
            node.put("holder", HOLDER);
            node.put("user", user);
            node.put("pid", pid);
            node.put("start", start);
            node.put("since", since);
            node.put("why", why);
            final byte[] bytes = JSON.writeValueAsString(node).getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MOST_RECORD) {
                throw new IllegalStateException("The record is larger than a reader takes");
            }
            // Made new under a name nobody can foresee, as every account may write beside it.
            final Path made = Files.createTempFile(file.getParent(), "." + HOLDER + "-", ".tmp");
            try {
                Files.write(made, bytes);
                // Whatever the process's umask is, every account reads the record.
                Files.setPosixFilePermissions(made, PosixFilePermissions.fromString("rw-r--r--"));
                Files.move(made, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (final IOException | RuntimeException failed) {
                Files.deleteIfExists(made);
                throw failed;
            }
        }

        /**
         * The process's start in clock ticks, field 22 of its {@code stat}; counted after the last
         * parenthesis, since the program's name before it may hold blanks and parentheses itself.
         */
        private static long started(final long pid) throws IOException {
            final String stat =
                    Files.readString(
                            Path.of("/proc/" + pid + "/stat"), StandardCharsets.ISO_8859_1);
            return Long.parseLong(stat.substring(stat.lastIndexOf(')') + 2).split(" ")[19]);
        }
    }
}
