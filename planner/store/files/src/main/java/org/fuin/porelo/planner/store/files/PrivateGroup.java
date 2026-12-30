package org.fuin.porelo.planner.store.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

/**
 * Tells whether a path its group may write is open to this account alone, as on systems that give
 * each person a group of their own and the umask 0002.
 */
public final class PrivateGroup {

    private PrivateGroup() {}

    /**
     * Whether a path's group is this account's own private one and no access list lets anybody else
     * in: with a list, the mode's group bits are its mask and say nothing of the group.
     *
     * @param path the path, a link not followed
     * @return whether only this account gets in through the group's bits
     * @throws IOException when it cannot be told
     */
    public static boolean holds(final Path path) throws IOException {
        if (LinuxFiles.hasAccessList(path)) {
            return false;
        }
        return holds(
                (Integer) Files.getAttribute(path, "unix:gid", LinkOption.NOFOLLOW_LINKS),
                PosixPrivateFiles.ownUid(),
                Files.readAllLines(Path.of("/etc/passwd")),
                Files.readAllLines(Path.of("/etc/group")));
    }

    /**
     * Whether a group is one account's own private group, as the account files give it: the
     * account's primary group in its own passwd line, no other account's primary group, and every
     * line naming it in the group file without another member. A missing or malformed entry counts
     * as shared. Accounts and groups only a name service knows are not seen.
     *
     * @param gid the group
     * @param uid the account
     * @param passwd the lines of {@code /etc/passwd}
     * @param group the lines of {@code /etc/group}
     * @return whether only that account is in the group
     */
    static boolean holds(
            final int gid, final int uid, final List<String> passwd, final List<String> group) {
        final String id = Integer.toString(gid);
        final String account = Integer.toString(uid);
        String name = "";
        for (final String line : passwd) {
            final String[] fields = line.split(":", -1);
            if (fields.length < 4) {
                continue;
            }
            if (fields[2].equals(account)) {
                name = fields[3].equals(id) ? fields[0] : "";
            } else if (fields[3].equals(id)) {
                return false;
            }
        }
        boolean named = false;
        for (final String line : group) {
            final String[] fields = line.split(":", -1);
            if (fields.length == 4 && fields[2].equals(id)) {
                if (!fields[3].isEmpty() && !fields[3].equals(name)) {
                    return false;
                }
                named = true;
            }
        }
        return !name.isEmpty() && named;
    }
}
