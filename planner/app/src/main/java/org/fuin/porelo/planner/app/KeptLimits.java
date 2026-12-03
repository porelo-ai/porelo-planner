package org.fuin.porelo.planner.app;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The limits line porelod last gave, kept in the planner's state directory for a start without the
 * option, which must not wait for porelod.
 */
final class KeptLimits {

    private static final Logger LOG = LoggerFactory.getLogger(KeptLimits.class);

    /** The file's name in the state directory. */
    static final String FILE = "limits";

    /** The most a line may be: four factors and their names, with room to spare. */
    private static final int MOST = 512;

    private final PrivateFiles files;

    private final Map<String, String> environment;

    private final String base;

    /**
     * Keeps the line in the state directory.
     *
     * @param files the platform's private files
     * @param environment the planner's environment
     * @param base a state directory given instead of the account's; empty for none
     */
    KeptLimits(final PrivateFiles files, final Map<String, String> environment, final String base) {
        this.files = files;
        this.environment = environment;
        this.base = base;
    }

    /**
     * The kept line's factors; called only under the planner's lock.
     *
     * @return the factors, or null when none is kept or what is kept is no line, which is said
     */
    @Nullable LimitFactors read() {
        try {
            final Path file = directory().resolve(FILE);
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            files.requireOwnFile(file, true);
            return LimitFactors.parse(new String(files.readItemFile(file, MOST), UTF_8).strip());
        } catch (final IOException | RuntimeException bad) {
            LOG.warn("The kept limits line is not taken, so every limit is at its default");
            LOG.debug("The kept limits line", bad);
            return null;
        }
    }

    /**
     * Keeps a line porelod gave when it differs from the kept one, and says so.
     *
     * @param line the line
     */
    void take(final String line) {
        try {
            final LimitFactors given = LimitFactors.parse(line);
            final Path directory = directory();
            final Path file = directory.resolve(FILE);
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && given.equals(read())) {
                return;
            }
            final Path written =
                    Files.createTempFile(directory, FILE, ".new", files.ownerOnlyFile());
            try {
                Files.writeString(written, given.line() + "\n", UTF_8);
                Files.move(
                        written,
                        file,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(written);
            }
            LOG.info("The next start without --limits takes porelod's line {}", given.line());
        } catch (final IOException | RuntimeException failed) {
            LOG.warn("porelod's limits line could not be kept for the next start");
            LOG.debug("porelod's limits line", failed);
        }
    }

    private Path directory() {
        return files.directories(
                base.isBlank() ? files.base(PrivateFiles.Kind.STATE, environment) : Path.of(base),
                true,
                PrivateFiles.Kind.STATE,
                files.steps(PrivateFiles.Kind.STATE));
    }
}
