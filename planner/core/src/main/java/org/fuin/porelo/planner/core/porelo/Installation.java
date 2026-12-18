package org.fuin.porelo.planner.core.porelo;

import java.util.Objects;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.jspecify.annotations.Nullable;

/**
 * Whether this computer has what plans need, the Matrix homeserver, supplied afresh without
 * depending on its storage or transport.
 */
@FunctionalInterface
public interface Installation {

    /** A computer with the homeserver, for callers that supply no installation reader. */
    Installation READY = Fact::ready;

    /**
     * Reads the current fact without waiting on a slow provider; an unavailable fact names its
     * reason instead of guessing.
     *
     * @return the fact
     */
    Fact read();

    /**
     * Reads the fact for a person's or a task's call of a plan: one that would refuse it and may be
     * out of date is asked anew first, so the first call after an installation is right.
     *
     * @return the fact
     */
    default Fact readForPlans() {
        return read();
    }

    /** What plans need, or the absence of a readable fact. */
    enum Kind {
        /** The homeserver is installed: plans are available. */
        READY,
        /** No homeserver, or one not completely installed: work runs without plans. */
        HOMESERVER_MISSING,
        /** It cannot be determined. */
        UNREADABLE
    }

    /**
     * One read of the installation.
     *
     * @param kind the kind, or UNREADABLE
     * @param reason why the fact is unreadable, present only under UNREADABLE
     */
    record Fact(Kind kind, @Nullable String reason) {

        /** Refuses incomplete or contradictory facts before they can decide a plan write. */
        public Fact {
            Objects.requireNonNull(kind);
            if (kind == Kind.UNREADABLE) {
                if (reason == null || reason.isBlank()) {
                    throw new IllegalArgumentException("An unreadable fact must name its reason.");
                }
            } else if (reason != null) {
                throw new IllegalArgumentException("Only UNREADABLE names a failure reason.");
            }
        }

        /**
         * @return an installation with the homeserver
         */
        public static Fact ready() {
            return new Fact(Kind.READY, null);
        }

        /**
         * @return an installation without the homeserver
         */
        public static Fact homeserverMissing() {
            return new Fact(Kind.HOMESERVER_MISSING, null);
        }

        /**
         * @param reason why the provider cannot read the fact
         * @return an unreadable fact
         */
        public static Fact unreadable(final String reason) {
            return new Fact(Kind.UNREADABLE, reason);
        }

        /**
         * @return whether the fact permits plans
         * @throws WorkRefusal when it is unreadable
         */
        public boolean plansAllowed() {
            if (kind == Kind.UNREADABLE) {
                throw WorkRefusal.installationUnreadable(Objects.requireNonNull(reason));
            }
            return kind == Kind.READY;
        }

        /**
         * Refuses a plan operation unless this read permits it.
         *
         * @param project the project's name
         * @throws WorkRefusal when plans are unavailable, or with the failure reason
         */
        public void requirePlans(final String project) {
            if (!plansAllowed()) {
                throw WorkRefusal.plansNeedHomeserver(project);
            }
        }

        /**
         * Refuses a plan read over every project unless this read permits it; the refusal names no
         * project.
         *
         * @throws WorkRefusal when plans are unavailable, or with the failure reason
         */
        public void requirePlans() {
            if (!plansAllowed()) {
                throw WorkRefusal.plansNeedHomeserver();
            }
        }
    }
}
