package org.fuin.porelo.planner.store.git;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import org.fuin.porelo.planner.store.files.PosixPrivateFiles;

/**
 * Checks the program {@code PORELO_EXECUTABLE} names before Git may run it with a login: an
 * absolute path that is its own real path, a regular file the account may run, which no other
 * account could change, and no directory above it either, so nothing can swap it between the check
 * and Git's run.
 */
interface PoreloExecutable {

    /**
     * Checks a path.
     *
     * @param value the variable's value
     * @return the path, exactly as checked
     * @throws IllegalStateException or {@link UncheckedIOException} when it is refused or cannot be
     *     checked
     */
    String checked(String value);

    /**
     * The check by owner and mode.
     *
     * @return the check
     */
    static PoreloExecutable ofSystem() {
        return new OnPosix(new OnPosix.RealNodes());
    }

    /**
     * Whether a group is one account's own private group, as the account files give it: the
     * account's primary group in its own passwd line, no other account's primary group, and every
     * line naming it in the group file without a member. A missing or malformed entry counts as
     * shared. Accounts and groups only a name service knows are not seen.
     *
     * @param gid the group
     * @param uid the account
     * @param passwd the lines of {@code /etc/passwd}
     * @param group the lines of {@code /etc/group}
     * @return whether only that account is in the group
     */
    static boolean privateGroup(
            final int gid, final int uid, final List<String> passwd, final List<String> group) {
        final String id = Integer.toString(gid);
        final String account = Integer.toString(uid);
        boolean primary = false;
        for (final String line : passwd) {
            final String[] fields = line.split(":", -1);
            if (fields.length < 4) {
                continue;
            }
            if (fields[2].equals(account)) {
                primary = fields[3].equals(id);
            } else if (fields[3].equals(id)) {
                return false;
            }
        }
        boolean named = false;
        for (final String line : group) {
            final String[] fields = line.split(":", -1);
            if (fields.length == 4 && fields[2].equals(id)) {
                if (!fields[3].isEmpty()) {
                    return false;
                }
                named = true;
            }
        }
        return primary && named;
    }

    /** The check by owner and mode, over what {@link Nodes} reads. */
    final class OnPosix implements PoreloExecutable {

        /** What the file system says of a path, so the rules can be proven over a fake. */
        interface Nodes {

            /**
             * This account's uid.
             *
             * @return the uid
             * @throws IOException when it cannot be read
             */
            int self() throws IOException;

            /**
             * A path's real path, every link followed.
             *
             * @param path the path
             * @return the real path
             * @throws IOException when it cannot be read
             */
            Path real(Path path) throws IOException;

            /**
             * A path itself, a link not followed.
             *
             * @param path the path
             * @return its kind, owner and mode
             * @throws IOException when it cannot be read
             */
            Node node(Path path) throws IOException;

            /**
             * Whether a path's group is this account's own private group: its primary group, which
             * no other account in {@code /etc/passwd} has as its own and whose member list in
             * {@code /etc/group} is empty.
             *
             * @param path the path, a link not followed
             * @return whether only this account is in the path's group
             * @throws IOException when it cannot be read
             */
            boolean privateGroup(Path path) throws IOException;
        }

        /**
         * One path as the file system has it.
         *
         * @param kind what it is
         * @param owner its owner's uid
         * @param mode its mode, the group bits holding a POSIX ACL's mask
         * @param executable whether this account may run it
         */
        record Node(Kind kind, int owner, int mode, boolean executable) {}

        /** What a path is. */
        enum Kind {
            /** A regular file. */
            FILE,
            /** A directory. */
            DIRECTORY,
            /** A link or anything else. */
            OTHER
        }

        private static final int GROUP_WRITE = 0020;

        private final Nodes nodes;

        OnPosix(final Nodes nodes) {
            this.nodes = nodes;
        }

        @Override
        public String checked(final String value) {
            final Path path = Path.of(value);
            if (!path.isAbsolute() || !path.equals(path.normalize())) {
                throw new IllegalStateException(value + " is not an absolute path in plain form");
            }
            try {
                final Path real = nodes.real(path);
                if (!real.equals(path)) {
                    throw new IllegalStateException(value + " is reached through a link");
                }
                final int uid = nodes.self();
                final Node file = nodes.node(path);
                if (file.kind() != Kind.FILE || !file.executable()) {
                    throw new IllegalStateException(
                            value + " is not a regular file this account may run");
                }
                if (file.owner() != 0 && file.owner() != uid) {
                    throw new IllegalStateException(
                            value
                                    + " belongs to account "
                                    + file.owner()
                                    + ", neither root nor this one");
                }
                requireWrittenByTheAccountAlone(path, file, "a file");
                for (Path dir = path.getParent(); dir != null; dir = dir.getParent()) {
                    final Node node = nodes.node(dir);
                    if (node.kind() != Kind.DIRECTORY) {
                        throw new IllegalStateException(dir + " is not a directory, or is a link");
                    }
                    if (node.owner() != 0 && node.owner() != uid) {
                        throw new IllegalStateException(
                                dir
                                        + " belongs to account "
                                        + node.owner()
                                        + ", neither root nor this one");
                    }
                    requireWrittenByTheAccountAlone(dir, node, "a directory");
                }
                return value;
            } catch (final IOException e) {
                throw new UncheckedIOException(value + " cannot be checked: " + e.getMessage(), e);
            }
        }

        // A sticky bit excuses nothing here: whoever may add a name may add the program's own.
        private void requireWrittenByTheAccountAlone(
                final Path path, final Node node, final String what) throws IOException {
            final boolean others = (node.mode() & PosixPrivateFiles.OTHERS_WRITE) != 0;
            final boolean group = (node.mode() & GROUP_WRITE) != 0;
            if (others || (group && !nodes.privateGroup(path))) {
                throw new IllegalStateException(
                        path
                                + " is "
                                + what
                                + (others
                                        ? " others can write"
                                        : " a group other than this account's own private one can write"));
            }
        }

        /** The real file system. */
        static final class RealNodes implements Nodes {

            @Override
            public int self() throws IOException {
                return PosixPrivateFiles.ownUid();
            }

            @Override
            public Path real(final Path path) throws IOException {
                return path.toRealPath();
            }

            @Override
            public boolean privateGroup(final Path path) throws IOException {
                final int gid =
                        (Integer) Files.getAttribute(path, "unix:gid", LinkOption.NOFOLLOW_LINKS);
                return PoreloExecutable.privateGroup(
                        gid,
                        PosixPrivateFiles.ownUid(),
                        Files.readAllLines(Path.of("/etc/passwd")),
                        Files.readAllLines(Path.of("/etc/group")));
            }

            @Override
            public Node node(final Path path) throws IOException {
                final BasicFileAttributes attributes =
                        Files.readAttributes(
                                path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                final Kind kind =
                        attributes.isRegularFile()
                                ? Kind.FILE
                                : attributes.isDirectory() ? Kind.DIRECTORY : Kind.OTHER;
                return new Node(
                        kind,
                        (Integer) Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS),
                        (Integer) Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS),
                        Files.isExecutable(path));
            }
        }
    }
}
