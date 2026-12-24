package org.fuin.porelo.planner.store.local;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.ItemsChoices;
import org.fuin.porelo.planner.store.ItemsDirectoryShape;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.files.DiskForce;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;

/**
 * The directory the person chose for each local project's stories and issues, kept in the planner's
 * own state on this computer and never in the project's files: {@code
 * $XDG_STATE_HOME/porelo-planner/<project>/items.json}. No file means the default directory. A
 * choice is written to a new file first, forced to the disk and moved into place, and its directory
 * is forced after it, so a reader, after a power cut too, sees the one before or the one after,
 * never a part.
 */
public final class ItemsDirectories implements ItemsChoices {

    /** The file a project's choice is kept in, inside its state directory. */
    static final String FILE = "items.json";

    /** The largest kept choice read, in bytes: a path with every character escaped, and more. */
    static final int MOST_BYTES = 2 * ItemsDirectoryShape.MOST_PATH_BYTES + 64;

    /** Why a directory is refused: it does not exist. */
    public static final String MISSING = "The directory does not exist.";

    /** Why a directory is refused: it is a file or something else. */
    public static final String NOT_A_DIRECTORY = "The path is not a directory.";

    /** Why a directory is refused: it, or a directory above it, is a link. */
    public static final String LINK = "The path is or passes through a symbolic link.";

    /** Why a directory is refused: another account owns it or may write it or one above it. */
    public static final String NOT_OWN = "The directory is not this account's alone.";

    /** Why a project's reads are refused: its kept choice cannot be read. */
    public static final String NOT_WRITTEN_HERE =
            "The kept choice of directory is not one the planner wrote.";

    private static final String DIRECTORY = "directory";

    private final PrivateFiles files;

    private final Map<String, String> environment;

    /** A state directory given instead of the account's; empty for none. */
    private final String base;

    private final DiskForce force;

    /**
     * Keeps the choices in the planner's state directory.
     *
     * @param files the account's checks of directories and files
     * @param environment the planner's environment, which names the state directory
     */
    public ItemsDirectories(final PrivateFiles files, final Map<String, String> environment) {
        this(files, environment, "");
    }

    /**
     * Keeps the choices in the state directory given instead of the account's, beside the work
     * records, as all the planner's state.
     *
     * @param files the account's checks of directories and files
     * @param environment the planner's environment, which names the state directory
     * @param base a state directory given instead of the account's; empty for none
     */
    public ItemsDirectories(
            final PrivateFiles files, final Map<String, String> environment, final String base) {
        this(files, environment, base, new DiskForce());
    }

    /**
     * Keeps the choices with its own steps to the disk.
     *
     * @param files the account's checks of directories and files
     * @param environment the planner's environment, which names the state directory
     * @param base a state directory given instead of the account's; empty for none
     * @param force the steps that let a choice survive a power cut
     */
    ItemsDirectories(
            final PrivateFiles files,
            final Map<String, String> environment,
            final String base,
            final DiskForce force) {
        this.force = force;
        this.files = files;
        this.environment = Map.copyOf(environment);
        this.base = base;
    }

    @Override
    public Kept kept(final String project) {
        final Path file;
        try {
            file = directory(project).resolve(FILE);
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                return new Default();
            }
            files.requireOwnFile(file, true);
        } catch (final IllegalStateException | UncheckedIOException e) {
            return new Unusable(
                    "the planner's state directory or its kept choice of directory is not this"
                            + " account's alone");
        }
        final byte[] bytes;
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MOST_BYTES + 1);
        } catch (final NoSuchFileException e) {
            return new Default();
        } catch (final IOException e) {
            return new Unusable("the kept choice of directory cannot be read");
        }
        final JsonNode node;
        try {
            node = bytes.length > MOST_BYTES ? null : LocalItem.JSON.readTree(bytes);
        } catch (final IOException e) {
            return new Unusable("the kept choice of directory is not one the planner wrote");
        }
        if (node == null
                || !node.isObject()
                || node.size() != 1
                || !node.path(DIRECTORY).isTextual()) {
            return new Unusable("the kept choice of directory is not one the planner wrote");
        }
        final Path directory = ItemsDirectoryShape.shaped(node.path(DIRECTORY).asText());
        return directory == null
                ? new Unusable("the kept choice of directory is not one the planner wrote")
                : new Chosen(directory);
    }

    @Override
    public synchronized void keep(final String project, final @Nullable Path directory) {
        final Path state = directory(project);
        final Path file = state.resolve(FILE);
        try {
            if (directory == null) {
                Files.deleteIfExists(file);
            } else {
                write(state, file, directory);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("The choice of directory cannot be kept", e);
        }
        forced(state);
    }

    @Override
    public synchronized void force(final String project) {
        forced(directory(project));
    }

    private void forced(final Path state) {
        try {
            force.directory(state);
        } catch (final IOException e) {
            throw new NotForced(e);
        }
    }

    private void write(final Path state, final Path file, final Path directory) throws IOException {
        final Path written = state.resolve(FILE + "." + UUID.randomUUID() + ".new");
        try {
            Files.createFile(written, files.ownerOnlyFile());
            Files.write(
                    written,
                    LocalItem.JSON.writeValueAsBytes(Map.of(DIRECTORY, directory.toString())),
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING);
            force.file(written);
            Files.move(
                    written,
                    file,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            // Removed on a failure alone: after the move, a failed removal would deny a choice that
            // stands.
            try {
                Files.deleteIfExists(written);
            } catch (final IOException left) {
                e.addSuppressed(left);
            }
            throw e;
        }
    }

    @Override
    public Path checked(final String text) {
        final String fault = ItemsDirectoryShape.shapeFault(text);
        if (fault != null) {
            throw new StoreException.ItemsDirectoryRefused(null, fault);
        }
        final Path directory = Path.of(text);
        check(files, directory);
        return directory;
    }

    /**
     * Checks a directory as {@link #checked} does, at every read of a store over it.
     *
     * @param files the account's checks
     * @param directory the directory
     * @throws StoreException.ItemsDirectoryRefused naming it when it cannot be used
     */
    static void check(final PrivateFiles files, final Path directory) {
        final String fault = fault(files, directory);
        if (fault != null) {
            throw new StoreException.ItemsDirectoryRefused(directory.toString(), fault);
        }
    }

    /**
     * Why a directory cannot be used, in one of the fixed phrases, or null when it can: each step
     * from the root is looked at without following a link, then the account's checks run.
     */
    private static @Nullable String fault(final PrivateFiles files, final Path directory) {
        final Path root = directory.getRoot();
        if (root == null) {
            return ItemsDirectoryShape.NOT_NORMAL;
        }
        Path walked = root;
        for (final Path step : directory) {
            walked = walked.resolve(step);
            final BasicFileAttributes attributes;
            try {
                attributes =
                        Files.readAttributes(
                                walked, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (final NoSuchFileException e) {
                return MISSING;
            } catch (final IOException e) {
                return NOT_OWN;
            }
            if (attributes.isSymbolicLink() || attributes.isOther()) {
                return LINK;
            }
            if (!attributes.isDirectory()) {
                return NOT_A_DIRECTORY;
            }
        }
        try {
            files.requireExistingDirectory(directory);
        } catch (final IllegalStateException | UncheckedIOException e) {
            // The checks' words name paths, which may name the person's account.
            return NOT_OWN;
        }
        return null;
    }

    /** The project's state directory, made or checked as the account's alone. */
    private Path directory(final String project) {
        final List<String> steps = new ArrayList<>(files.steps(PrivateFiles.Kind.STATE));
        steps.add(Ids.name(project));
        return files.directories(
                base.isBlank() ? files.base(PrivateFiles.Kind.STATE, environment) : Path.of(base),
                true,
                PrivateFiles.Kind.STATE,
                steps);
    }
}
