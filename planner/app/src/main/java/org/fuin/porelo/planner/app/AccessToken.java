package org.fuin.porelo.planner.app;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import org.fuin.porelo.planner.client.PlannerSignature;

/**
 * The secret a caller proves it holds, never sends, to be the planner's owner: 32 random bytes,
 * made when the planner starts.
 *
 * <p>Made at run time on purpose: a value made while the native image is built would be the same in
 * every copy of the executable.
 */
public final class AccessToken {

    private static final int BYTES = 32;

    /** The label of the run digest, which no other use of the token shares. */
    static final String RUN = PlannerSignature.RUN;

    private final byte[] value;

    private AccessToken(final byte[] value) {
        this.value = value;
    }

    /**
     * Makes a new token.
     *
     * @return A token no other start has.
     */
    public static AccessToken random() {
        final byte[] bytes = new byte[BYTES];
        new SecureRandom().nextBytes(bytes);
        return new AccessToken(
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(bytes)
                        .getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * The digest that binds a task's signature to this planner run: the SHA-256 of the ASCII label
     * {@value #RUN}, one zero byte and the token's UTF-8 bytes. A task signs it without sending it,
     * so a signature made for one run fails at every later run, whose token is new.
     *
     * @return The 32 bytes of the digest.
     */
    byte[] runDigest() {
        return PlannerSignature.runDigest(text());
    }

    /**
     * The token as the address file writes it, for the owner alone.
     *
     * @return The token's text.
     */
    String text() {
        return new String(value, StandardCharsets.US_ASCII);
    }

    /** Never the token itself, so a log line or an error cannot show it. */
    @Override
    public String toString() {
        return "AccessToken[hidden]";
    }
}
