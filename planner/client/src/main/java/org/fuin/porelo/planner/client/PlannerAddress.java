package org.fuin.porelo.planner.client;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Where the person's planner listens and the token its calls are signed under, read from {@code
 * porelo-planner/planner.json} in the account's runtime directory under the checks the window holds
 * it to. The planner's lock beside it is never taken: a starting planner would race it, and a file
 * a dead planner left is found out by its proof.
 *
 * @param port The planner's port on the loopback address.
 * @param token The token every call is signed under; never sent, never shown.
 */
public record PlannerAddress(int port, String token) {

    /** The directory under the runtime directory. */
    public static final String DIRECTORY = "porelo-planner";

    /** The file the planner writes there. */
    public static final String FILE = "planner.json";

    /** More than the planner ever writes. */
    public static final int MOST = 4096;

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._~+/=-]+");

    private static final int TYPE = 0xf000;
    static final int DIRECTORY_TYPE = 0x4000;
    static final int FILE_TYPE = 0x8000;
    private static final int LINK_TYPE = 0xa000;
    private static final int OTHERS_WRITE = 0x12;
    private static final int STICKY = 0x200;

    /** Never the token, so a log line or an error cannot show it. */
    @Override
    public String toString() {
        return "PlannerAddress[port=" + port + "]";
    }

    /** Why an address file cannot be used. */
    public enum Reason {
        /** There is no file: no planner runs for this account. */
        NOT_RUNNING,
        /**
         * The file, or a directory above it, is not as the planner writes it, or could have been
         * placed by another account.
         */
        REFUSED
    }

    /** An address file that cannot be used; its message never holds the token. */
    public static final class Unreadable extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** Why. */
        private final Reason reason;

        /**
         * Makes one.
         *
         * @param reason Why.
         * @param message What was found, never the token.
         * @param cause What failed, if anything.
         */
        public Unreadable(
                final Reason reason, final String message, final @Nullable Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        /**
         * Why the file cannot be used.
         *
         * @return The reason.
         */
        public Reason reason() {
            return reason;
        }
    }

    /**
     * Reads the address file under a runtime directory, checked against an account.
     *
     * @param runtimeDirectory The runtime directory, an absolute path: {@code XDG_RUNTIME_DIR} or
     *     {@code /run/user/<uid>}, as the caller chooses.
     * @param uid The account's uid.
     * @return The address.
     * @throws Unreadable {@link Reason#NOT_RUNNING} when there is no file, {@link Reason#REFUSED}
     *     when it, or a directory above it, could have been placed by another account or is not as
     *     the planner writes it.
     */
    public static PlannerAddress read(final Path runtimeDirectory, final long uid) {
        final String runtime = runtimeDirectory.toString();
        if (!runtime.startsWith("/")) {
            throw refused("the runtime directory is not an absolute path");
        }
        final List<String> steps = new ArrayList<>();
        for (final String step : runtime.split("/")) {
            if (step.equals(".") || step.equals("..")) {
                // A link could stand where the checks below see a directory.
                throw refused("the runtime directory names . or ..");
            }
            if (!step.isEmpty()) {
                steps.add(step);
            }
        }
        final Path base;
        try {
            base = Path.of("/", steps.toArray(String[]::new));
        } catch (final InvalidPathException ex) {
            throw refused("the runtime directory is no usable path: " + ex.getReason(), ex);
        }
        Path above = Path.of("/");
        for (final String step : steps) {
            above(above, uid);
            above = above.resolve(step);
        }
        final Path real = real(base, uid);
        final Path directory = real.resolve(DIRECTORY);
        final Path file = directory.resolve(FILE);
        ownOnly(real, uid, DIRECTORY_TYPE, file);
        ownOnly(directory, uid, DIRECTORY_TYPE, file);
        ownOnly(file, uid, FILE_TYPE, file);
        return parse(bounded(file), file.toString());
    }

    /**
     * Reads an address file's text: one JSON object with {@code port} and {@code token}; the other
     * members the planner writes are passed over.
     *
     * @param text The file's text.
     * @return The address.
     * @throws Unreadable {@link Reason#REFUSED} when the text is not of that form.
     */
    public static PlannerAddress parse(final String text) {
        return parse(text, "the address file");
    }

    private static PlannerAddress parse(final String text, final String file) {
        final Map<String, Object> fields;
        try {
            fields = FlatJson.object(text);
        } catch (final IllegalArgumentException ex) {
            throw refused(file + " is not a flat JSON object: " + ex.getMessage());
        }
        if (!(fields.get("port") instanceof BigInteger port)
                || !(fields.get("token") instanceof String token)) {
            throw refused(file + " lacks a port or a token");
        }
        if (port.signum() < 1 || port.compareTo(BigInteger.valueOf(65535)) > 0) {
            throw refused(file + " names a port out of range");
        }
        if (!TOKEN.matcher(token).matches()) {
            throw refused(file + " holds an empty or malformed token");
        }
        return new PlannerAddress(port.intValueExact(), token);
    }

    /**
     * The runtime directory reached without a link: every directory above it on its real path is
     * checked as well, so a link above it cannot lead the read where another account may change
     * what it finds.
     */
    private static Path real(final Path base, final long own) {
        final Path parent = base.getParent();
        final Path name = base.getFileName();
        if (parent == null || name == null) {
            throw refused("the runtime directory is the root directory");
        }
        final Path real;
        try {
            real = parent.toRealPath();
        } catch (final NoSuchFileException ex) {
            throw notRunning(base.resolve(DIRECTORY).resolve(FILE), ex);
        } catch (final IOException ex) {
            throw refused(parent + " cannot be resolved: " + ex.getMessage(), ex);
        }
        final Path root = real.getRoot();
        Path above = root == null ? Path.of("/") : root;
        above(above, own);
        for (final Path step : real) {
            above = above.resolve(step);
            above(above, own);
        }
        return real.resolve(name);
    }

    private static String bounded(final Path file) {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            final byte[] bytes = in.readNBytes(MOST + 1);
            if (bytes.length > MOST) {
                throw refused(file + " is too large");
            }
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (final CharacterCodingException ex) {
            throw refused(file + " is not UTF-8", ex);
        } catch (final NoSuchFileException ex) {
            // Gone while it was read, as when the planner stops.
            throw notRunning(file, ex);
        } catch (final IOException ex) {
            throw refused(file + " cannot be read: " + ex.getMessage(), ex);
        }
    }

    /**
     * Refuses a directory above the runtime directory that another account could change: one not
     * root's or this account's, or one others may write that is not sticky. A link of root or this
     * account is followed, as the window follows it.
     */
    private static void above(final Path path, final long own) {
        final Entry entry = entry(path, path);
        if (entry.owner() != 0 && entry.owner() != own) {
            throw refused(path + " belongs to another account");
        }
        if ((entry.mode() & TYPE) == LINK_TYPE) {
            return;
        }
        if ((entry.mode() & TYPE) != DIRECTORY_TYPE) {
            throw refused(path + " is not a directory");
        }
        if ((entry.mode() & OTHERS_WRITE) != 0 && (entry.mode() & STICKY) == 0) {
            throw refused(path + " may be changed by other accounts");
        }
    }

    /** Refuses a path unless it is of a type, no link, this account's and closed to all others. */
    static void ownOnly(final Path path, final long own, final int type, final Path file) {
        final Entry entry = entry(path, file);
        if ((entry.mode() & TYPE) != type) {
            throw refused(path + " is not a " + (type == FILE_TYPE ? "file" : "directory"));
        }
        if (entry.owner() != own) {
            throw refused(path + " belongs to another account");
        }
        // The planner makes them owner-only; one others may open has leaked its token.
        if ((entry.mode() & 0x3f) != 0) {
            throw refused(path + " may be read or written by other accounts");
        }
    }

    /** A path's owner and mode, of a link itself. */
    private record Entry(long owner, int mode) {}

    private static Entry entry(final Path path, final Path file) {
        try {
            final Map<String, Object> read =
                    Files.readAttributes(path, "unix:uid,mode", LinkOption.NOFOLLOW_LINKS);
            if (read.get("uid") instanceof Number owner
                    && read.get("mode") instanceof Number mode) {
                return new Entry(owner.longValue(), mode.intValue());
            }
            throw refused(path + " names no owner or mode");
        } catch (final NoSuchFileException ex) {
            throw notRunning(file, ex);
        } catch (final IOException | UnsupportedOperationException ex) {
            throw refused(path + " cannot be read: " + ex.getMessage(), ex);
        }
    }

    private static Unreadable notRunning(final Path file, final Exception cause) {
        return new Unreadable(
                Reason.NOT_RUNNING, "no planner runs: " + file + " cannot be read", cause);
    }

    private static Unreadable refused(final String why) {
        return refused(why, null);
    }

    private static Unreadable refused(final String why, final @Nullable Throwable cause) {
        return new Unreadable(Reason.REFUSED, "the planner's address is refused: " + why, cause);
    }
}
