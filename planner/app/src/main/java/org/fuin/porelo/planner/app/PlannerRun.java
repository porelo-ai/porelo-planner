package org.fuin.porelo.planner.app;

import java.security.SecureRandom;

/**
 * One start of the planner, named by 32 random bytes that {@code GET /run} answers on the tasks'
 * socket: not secret, since a task's signature over a request is what counts, but new at each
 * start, so a signature made for an earlier start fails at this one.
 */
public final class PlannerRun {

    private final byte[] bytes;

    private PlannerRun(final byte[] bytes) {
        this.bytes = bytes;
    }

    /**
     * A new run.
     *
     * @return The run, its bytes drawn from the system's strong source.
     */
    public static PlannerRun random() {
        final byte[] bytes = new byte[org.fuin.porelo.planner.client.PlannerSignature.RUN_BYTES];
        new SecureRandom().nextBytes(bytes);
        return new PlannerRun(bytes);
    }

    /**
     * A run of given bytes, for a test.
     *
     * @param bytes The run's bytes.
     * @return The run.
     */
    static PlannerRun of(final byte[] bytes) {
        return new PlannerRun(bytes.clone());
    }

    /**
     * The run's bytes.
     *
     * @return A copy.
     */
    public byte[] bytes() {
        return bytes.clone();
    }

    @Override
    public String toString() {
        return "PlannerRun";
    }
}
