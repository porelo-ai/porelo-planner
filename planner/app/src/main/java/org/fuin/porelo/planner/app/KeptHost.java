package org.fuin.porelo.planner.app;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.fuin.porelo.planner.store.files.PrivateFiles;

/**
 * The planner's own host id, which a released plan writes into each issue's field Plan: a random id
 * made at the first start, kept in the state directory beside the work records and read at each
 * start. It names no machine. A planner whose id cannot be read, or is gone while plans are kept,
 * does not start: a new id would leave every issue its plans hold to a host that no longer exists.
 */
final class KeptHost {

    /** The file's name in the state directory. */
    static final String FILE = "host-id";

    /** The folder below a project's record that holds its plans. */
    private static final String PLANS = "plans";

    /** The most the file may hold: one id and its line end, with room to spare. */
    private static final int MOST = 128;

    private final PrivateFiles files;

    private final Map<String, String> environment;

    private final String base;

    private final DurableFile durable;

    private final Supplier<UUID> made;

    /**
     * Keeps the id in the state directory.
     *
     * @param files the platform's private files
     * @param environment the planner's environment
     * @param base a state directory given instead of the account's; empty for none
     */
    KeptHost(final PrivateFiles files, final Map<String, String> environment, final String base) {
        this(files, environment, base, new DurableFile(files), UUID::randomUUID);
    }

    /** Keeps the id with the durable file given, a new id made as told. */
    KeptHost(
            final PrivateFiles files,
            final Map<String, String> environment,
            final String base,
            final DurableFile durable,
            final Supplier<UUID> made) {
        this.files = files;
        this.environment = environment;
        this.base = base;
        this.durable = durable;
        this.made = made;
    }

    /**
     * The kept id, made and written once when the state directory holds none and no plan.
     *
     * @return the id
     * @throws IllegalStateException when it cannot be read or written, or is gone while plans are
     *     kept; the message says which
     */
    String id() {
        final Path directory;
        try {
            directory = directory();
        } catch (final RuntimeException refused) {
            throw new IllegalStateException(
                    "The planner's state directory is refused, so its host id cannot be read: "
                            + refused.getMessage(),
                    refused);
        }
        final Path file = directory.resolve(FILE);
        final byte[] kept;
        try {
            durable.removeLeftovers(file);
            kept = durable.read(file, MOST);
        } catch (final IOException failed) {
            throw new IllegalStateException(
                    "The planner's host id in " + FILE + " cannot be read: " + failed.getMessage(),
                    failed);
        }
        if (kept != null) {
            return parsed(new String(kept, UTF_8));
        }
        if (plansKept(directory)) {
            throw new IllegalStateException(
                    "The planner's host id in "
                            + FILE
                            + " is gone while plans are kept; a new one would leave their"
                            + " issues to no planner");
        }
        final String id = made.get().toString();
        try {
            durable.write(file, (id + "\n").getBytes(UTF_8));
        } catch (final IOException failed) {
            throw new IllegalStateException(
                    "The planner's host id cannot be written to "
                            + FILE
                            + ": "
                            + failed.getMessage(),
                    failed);
        }
        return id;
    }

    /** The id the file holds, refused unless it is one id as this class writes it. */
    private static String parsed(final String text) {
        final String id = text.strip();
        try {
            if (UUID.fromString(id).toString().equals(id)) {
                return id;
            }
        } catch (final IllegalArgumentException notAnId) {
            // Named below, with the file.
        }
        throw new IllegalStateException(
                "The planner's host id in " + FILE + " is no id the planner wrote");
    }

    /**
     * Whether any project in the state directory keeps a plans folder. Each entry is looked at
     * itself, never through a link: a file beside the projects, such as the id's own, is passed
     * over; a link or any other entry that is no folder, a project folder that cannot be looked
     * into, and a plans entry that is no folder are refused, since plans may be kept there.
     */
    private static boolean plansKept(final Path directory) {
        try (DirectoryStream<Path> projects = Files.newDirectoryStream(directory)) {
            for (final Path project : projects) {
                final BasicFileAttributes entry =
                        Files.readAttributes(
                                project, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (entry.isRegularFile()) {
                    continue;
                }
                if (!entry.isDirectory()) {
                    throw new IOException(project.getFileName() + " is no folder and no file");
                }
                final BasicFileAttributes plans;
                try {
                    plans =
                            Files.readAttributes(
                                    project.resolve(PLANS),
                                    BasicFileAttributes.class,
                                    LinkOption.NOFOLLOW_LINKS);
                } catch (final NoSuchFileException none) {
                    continue;
                }
                if (plans.isDirectory()) {
                    return true;
                }
                throw new IOException(project.getFileName() + "/" + PLANS + " is no folder");
            }
            return false;
        } catch (final IOException | RuntimeException failed) {
            throw new IllegalStateException(
                    "The planner's state directory cannot be looked into, so a missing host id"
                            + " cannot be made safely: "
                            + failed.getMessage(),
                    failed);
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
