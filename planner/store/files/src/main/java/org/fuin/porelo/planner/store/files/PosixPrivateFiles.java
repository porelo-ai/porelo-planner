package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The planner's private files on Linux: directories of mode {@code rwx------} and files of mode
 * {@code rw-------}, owned by the account, under directories only root or the account can change
 * or, when others may write them, sticky ones.
 */
public final class PosixPrivateFiles implements PrivateFiles {

    private static final Set<PosixFilePermission> OWNER_ONLY_DIRECTORY =
            PosixFilePermissions.fromString("rwx------");

    private static final Set<PosixFilePermission> OWNER_ONLY_FILE =
            PosixFilePermissions.fromString("rw-------");

    /** Group or others may write: refused above a runtime or state directory. */
    static final int GROUP_OR_OTHERS_WRITE = 0022;

    /** Others may write: refused above the clones, whose directories a group may share. */
    public static final int OTHERS_WRITE = 0002;

    private static final int STICKY = 01000;

    private static final Path RUN_USER = Path.of("/run/user");

    private final DiskForce force;

    /** The system's private files. */
    public PosixPrivateFiles() {
        this(new DiskForce());
    }

    /**
     * The system's private files with their own steps to the disk.
     *
     * @param force the steps that let a directory made survive a power cut
     */
    PosixPrivateFiles(final DiskForce force) {
        this.force = force;
    }

    @Override
    public Path base(final Kind kind, final Map<String, String> environment) {
        return switch (kind) {
            case RUNTIME -> runtime(environment);
            case STATE, LOGS -> under(environment, "XDG_STATE_HOME", ".local/state");
            case DATA -> under(environment, "XDG_DATA_HOME", ".local/share");
            case CACHE -> under(environment, "XDG_CACHE_HOME", ".cache");
        };
    }

    @Override
    public List<String> steps(final Kind kind) {
        return kind == Kind.LOGS ? List.of("porelo", "logs") : List.of("porelo-planner");
    }

    @Override
    public Path directories(
            final Path base, final boolean create, final Kind kind, final List<String> steps) {
        try {
            if (!base.isAbsolute() || !base.equals(base.normalize())) {
                throw new IllegalStateException(base + " is not in its plain form");
            }
            final int uid = ownUid();
            final List<Path> made = new ArrayList<>();
            if (create) {
                for (Path missing = base;
                        missing != null && !Files.exists(missing, LinkOption.NOFOLLOW_LINKS);
                        missing = missing.getParent()) {
                    made.add(missing);
                }
            }
            if (!made.isEmpty()) {
                Files.createDirectories(
                        base, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY));
            }
            // A runtime directory is the account's alone.
            if (kind == Kind.RUNTIME) {
                requireOwnersAlone(base, uid);
            }
            requireNoWayRound(base, uid, kind == Kind.CACHE ? OTHERS_WRITE : GROUP_OR_OTHERS_WRITE);
            lasting(kind, made);
            Path directory = base;
            for (int i = 0; i < steps.size(); i++) {
                directory = directory.resolve(steps.get(i));
                if (createOwnerOnly(directory)) {
                    lasting(kind, List.of(directory));
                }
                if (kind == Kind.LOGS && i < steps.size() - 1) {
                    requireOnTheWay(directory, uid);
                } else {
                    requireOwnersAlone(directory, uid);
                }
            }
            return directory;
        } catch (final IOException e) {
            throw new UncheckedIOException(base + " cannot be used: " + e.getMessage(), e);
        }
    }

    @Override
    public void requireExistingDirectory(final Path directory) {
        try {
            if (!directory.isAbsolute() || !directory.equals(directory.normalize())) {
                throw new IllegalStateException(directory + " is not an absolute plain path");
            }
            final int uid = ownUid();
            requireOwnersAlone(directory, uid);
            requireNoWayRound(directory, uid, GROUP_OR_OTHERS_WRITE);
        } catch (final IOException e) {
            throw new UncheckedIOException(directory + " cannot be checked: " + e.getMessage(), e);
        }
    }

    /**
     * Reads an item file judged on its open descriptor; its mode is not asked, since its directory
     * is the account's alone and a file a person writes by hand takes the mode of their editor.
     */
    @Override
    public byte[] readItemFile(final Path file, final int most) throws IOException {
        return LinuxFiles.read(file, most);
    }

    @Override
    public FileAttribute<?>[] ownerOnlyFile() {
        return new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE)};
    }

    @Override
    public void requireOwnFile(final Path file, final boolean alone) {
        try {
            final BasicFileAttributes attributes =
                    Files.readAttributes(
                            file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile()) {
                throw new IllegalStateException(file + " is not a file, or is a link");
            }
            final int owner =
                    (Integer) Files.getAttribute(file, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            if (owner != ownUid()) {
                throw new IllegalStateException(file + " belongs to another account");
            }
            if (alone
                    && (!Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)
                                    .equals(OWNER_ONLY_FILE)
                            || ((Number)
                                                    Files.getAttribute(
                                                            file,
                                                            "unix:nlink",
                                                            LinkOption.NOFOLLOW_LINKS))
                                            .intValue()
                                    != 1)) {
                throw new IllegalStateException(
                        file + " is open to others or has a second name, not rw------- alone");
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(file + " cannot be checked: " + e.getMessage(), e);
        }
    }

    /**
     * This account's uid.
     *
     * @return the uid the process runs as
     * @throws IOException when it cannot be read
     */
    public static int ownUid() throws IOException {
        return (Integer) Files.getAttribute(Path.of("/proc/self"), "unix:uid");
    }

    private static Path runtime(final Map<String, String> environment) {
        final String runtime = environment.getOrDefault("XDG_RUNTIME_DIR", "");
        if (!runtime.isBlank()) {
            return Path.of(runtime);
        }
        // The window reads the same place when XDG_RUNTIME_DIR is unset.
        try {
            return RUN_USER.resolve(String.valueOf(ownUid()));
        } catch (final IOException e) {
            throw new IllegalStateException("this account's uid cannot be read: " + e, e);
        }
    }

    private static Path under(
            final Map<String, String> environment, final String variable, final String inHome) {
        final String own = environment.get(variable);
        if (own != null && !own.isEmpty() && Path.of(own).isAbsolute()) {
            return Path.of(own);
        }
        final String home = environment.get("HOME");
        if (home == null || !Path.of(home).isAbsolute()) {
            throw new IllegalStateException(
                    "Neither " + variable + " nor HOME names an absolute directory");
        }
        return Path.of(home).resolve(inHome);
    }

    /**
     * Forces the parent of each directory just made for the items or the state, so what is saved in
     * it is not lost with it. On a failure they are removed again, or the next call would find them
     * and force nothing.
     *
     * @param made the directories made, the deepest first
     */
    private void lasting(final Kind kind, final List<Path> made) throws IOException {
        if (kind != Kind.DATA && kind != Kind.STATE) {
            return;
        }
        try {
            for (final Path directory : made) {
                force.directory(Objects.requireNonNull(directory.getParent()));
            }
        } catch (final IOException e) {
            for (final Path directory : made) {
                try {
                    Files.deleteIfExists(directory);
                } catch (final IOException left) {
                    e.addSuppressed(left);
                }
            }
            throw e;
        }
    }

    /**
     * Makes the directory owner-only unless it exists; one made by a racing start is checked.
     *
     * @return whether it was made
     */
    private static boolean createOwnerOnly(final Path directory) throws IOException {
        try {
            Files.createDirectory(
                    directory, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY));
        } catch (final FileAlreadyExistsException exists) {
            return false;
        }
        // The umask may have taken bits the attribute asked for; owner-only is set again exactly.
        Files.setPosixFilePermissions(directory, OWNER_ONLY_DIRECTORY);
        return true;
    }

    private static void requireOwnersAlone(final Path path, final int uid) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException(path + " is not a directory, or is a link");
        }
        final int owner = (Integer) Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
        if (owner != uid) {
            throw new IllegalStateException(
                    path + " belongs to account " + owner + ", not to this one (" + uid + ")");
        }
        final Set<PosixFilePermission> mode =
                Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (!mode.equals(OWNER_ONLY_DIRECTORY)) {
            throw new IllegalStateException(
                    path + " has mode " + PosixFilePermissions.toString(mode) + ", not rwx------");
        }
    }

    /**
     * Refuses a shared directory on the way to the log that is a link, another account's, or one
     * the group or others may write: each lets another account swap the log's directory.
     */
    private static void requireOnTheWay(final Path path, final int uid) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException(path + " is not a directory, or is a link");
        }
        final int owner = (Integer) Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
        if (owner != uid) {
            throw new IllegalStateException(
                    path + " belongs to account " + owner + ", not to this one (" + uid + ")");
        }
        final int mode = (Integer) Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS);
        if ((mode & GROUP_OR_OTHERS_WRITE) != 0) {
            throw new IllegalStateException(path + " is a directory the group or others can write");
        }
    }

    /**
     * Refuses a base reached through a link anywhere on its way, or lying under a directory another
     * account could rename it out of: each lets the place be swapped between the check and the
     * write.
     */
    private static void requireNoWayRound(final Path base, final int uid, final int writable)
            throws IOException {
        final Path real = base.toRealPath();
        if (!real.equals(base)) {
            throw new IllegalStateException(base + " is reached through a link, as " + real);
        }
        for (Path dir = base; dir != null; dir = dir.getParent()) {
            requireSafeAncestor(
                    dir,
                    (Integer) Files.getAttribute(dir, "unix:uid", LinkOption.NOFOLLOW_LINKS),
                    (Integer) Files.getAttribute(dir, "unix:mode", LinkOption.NOFOLLOW_LINKS),
                    uid,
                    writable);
        }
    }

    /**
     * Refuses a directory on the way that another account could rename what lies below it out of:
     * one owned by neither root nor the account, or one others may write without the sticky bit.
     *
     * @param dir the directory, for the refusal's words
     * @param owner its owner's uid
     * @param mode its mode, the group bits holding a POSIX ACL's mask
     * @param uid this account's uid
     * @param writable the write bits refused: {@link #OTHERS_WRITE} or {@link
     *     #GROUP_OR_OTHERS_WRITE}
     * @throws IllegalStateException when another account could swap what lies below it
     */
    static void requireSafeAncestor(
            final Object dir, final int owner, final int mode, final int uid, final int writable) {
        if (owner != 0 && owner != uid) {
            throw new IllegalStateException(
                    dir + " belongs to account " + owner + ", neither root nor this one");
        }
        if ((mode & writable) != 0 && (mode & STICKY) == 0) {
            throw new IllegalStateException(
                    dir
                            + " is a directory "
                            + (writable == OTHERS_WRITE ? "others" : "its group or others")
                            + " can write, without the sticky bit");
        }
    }
}
