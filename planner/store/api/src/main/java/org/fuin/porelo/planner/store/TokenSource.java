package org.fuin.porelo.planner.store;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Gives the person's token for a forge. {@link TokenHold} holds it across saves for at most its
 * bound, in memory only; a poll, a look and a read ask each time.
 */
@FunctionalInterface
public interface TokenSource {

    /**
     * Answers the person's token for the forge.
     *
     * @param origin the forge's origin, checked by {@link #checkedOrigin(URI)}
     * @return the token, never blank
     * @throws org.fuin.porelo.planner.store.StoreException.NoForgeAccess if no token is lent for
     *     it, naming the origin and no right
     */
    String token(URI origin);

    /**
     * Answers the person's token for the forge as the source gives it now, never one held, so a
     * vault locked since is told as locked.
     *
     * @param origin the forge's origin, checked by {@link #checkedOrigin(URI)}
     * @return the token, never blank
     * @throws org.fuin.porelo.planner.store.StoreException.NoForgeAccess if no token is lent for
     *     it, naming the origin and no right
     */
    default String fresh(final URI origin) {
        return token(origin);
    }

    /**
     * Says the forge or Git refused the token, so a token held is asked anew at the next ask; a
     * source that holds nothing does nothing.
     *
     * @param origin the forge's origin
     */
    default void refused(final URI origin) {}

    /**
     * Says the helper answered that the vault is locked, so every token held is dropped, each time
     * it is said; a source that holds nothing does nothing.
     */
    default void locked() {}

    /** Says a project was closed, so every token held is dropped. */
    default void dropped() {}

    /**
     * Tells when the token held for the forge is asked anew beside the saves.
     *
     * @param origin the forge's origin
     * @return the time left, zero when it is due, or null when there is nothing to ask for
     */
    default @Nullable Duration refreshIn(final URI origin) {
        return null;
    }

    /**
     * Asks anew for the token held for the forge if that is due.
     *
     * @param origin the forge's origin
     */
    default void refresh(final URI origin) {}

    /**
     * Refuses any address but an {@code https} origin without user, path, query or fragment, so a
     * token is never asked for, or sent to, an address a changed file slipped in. A port other than
     * https's own stays part of the origin, as an Enterprise Server may answer on one; the token is
     * bound to the whole origin, port included, so it never goes to another port of the host. A
     * port is one TCP can name, 1 to 65535; https's own, 443, is left out, so one origin has one
     * form.
     *
     * @param origin the address
     * @return the same address
     * @throws IllegalArgumentException if it is not such an origin
     */
    static URI checkedOrigin(final URI origin) {
        final String host = origin.getHost();
        final boolean plain =
                "https".equals(origin.getScheme())
                        && host != null
                        && host.equals(host.toLowerCase(Locale.ROOT))
                        && origin.getRawUserInfo() == null
                        && ownPort(origin.getPort())
                        && (origin.getRawPath() == null || origin.getRawPath().isEmpty())
                        && origin.getRawQuery() == null
                        && origin.getRawFragment() == null
                        && origin.toString()
                                .equals(
                                        "https://"
                                                + host
                                                + (origin.getPort() == -1
                                                        ? ""
                                                        : ":" + origin.getPort()));
        if (!plain) {
            throw new IllegalArgumentException(
                    "A forge is an https origin without user, path, query or fragment");
        }
        return origin;
    }

    /** Whether a URI's port is none or one an origin names: 1 to 65535, https's own left out. */
    private static boolean ownPort(final int port) {
        return port == -1 || port >= 1 && port <= 65535 && port != 443;
    }
}
