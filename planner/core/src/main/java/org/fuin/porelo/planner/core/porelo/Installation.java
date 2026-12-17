package org.fuin.porelo.planner.core.porelo;

import java.util.Objects;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.jspecify.annotations.Nullable;

/** The installation fact, supplied afresh without depending on its storage or transport. */
@FunctionalInterface
public interface Installation {

    /** A full installation for callers that supply no installation reader. */
    Installation FULL = Fact::full;

    /**
     * Reads the current fact; an unavailable fact names its reason instead of guessing its kind.
     *
     * @return the fact
     */
    Fact read();

    /**
     * Whether the current installation permits plans.
     *
     * @return true only under FULL
     * @throws WorkRefusal when the fact is unreadable
     */
    default boolean plansAllowed() {
        return read().plansAllowed();
    }

    /** The installation kind, or the absence of a readable fact. */
    enum Kind {
        /** Plans are available. */
        FULL,
        /** Work runs without plans. */
        MINIMAL,
        /** The installation cannot be determined. */
        UNREADABLE
    }

    /**
     * One read of the installation; the port owns the words and command for reaching FULL.
     *
     * @param kind the kind, or UNREADABLE
     * @param step the step to FULL, present only under MINIMAL
     * @param command the console command, present only under MINIMAL and never executed here
     * @param reason why the fact is unreadable, present only under UNREADABLE
     */
    record Fact(
            Kind kind, @Nullable String step, @Nullable String command, @Nullable String reason) {

        /** Refuses incomplete or contradictory facts before they can decide a plan write. */
        public Fact {
            Objects.requireNonNull(kind);
            if (kind == Kind.MINIMAL) {
                checked(step);
                checked(command);
            } else if (step != null || command != null) {
                throw new IllegalArgumentException("Only MINIMAL names a step to FULL.");
            }
            if (kind == Kind.UNREADABLE) {
                checked(reason);
            } else if (reason != null) {
                throw new IllegalArgumentException("Only UNREADABLE names a failure reason.");
            }
        }

        /**
         * @return a readable full installation
         */
        public static Fact full() {
            return new Fact(Kind.FULL, null, null, null);
        }

        /**
         * @param step the step supplied by the installation provider
         * @param command its console command
         * @return a readable minimal installation
         */
        public static Fact minimal(final String step, final String command) {
            return new Fact(Kind.MINIMAL, step, command, null);
        }

        /**
         * @param reason why the provider cannot read the fact
         * @return an unreadable fact
         */
        public static Fact unreadable(final String reason) {
            return new Fact(Kind.UNREADABLE, null, null, reason);
        }

        /**
         * @return whether the fact permits plans
         * @throws WorkRefusal when it is unreadable
         */
        public boolean plansAllowed() {
            if (kind == Kind.UNREADABLE) {
                throw WorkRefusal.installationUnreadable(Objects.requireNonNull(reason));
            }
            return kind == Kind.FULL;
        }

        /**
         * Refuses a plan operation unless this read permits it.
         *
         * @param project the project's name
         * @throws WorkRefusal when plans are unavailable, naming the step or failure reason
         */
        public void requirePlans(final String project) {
            if (!plansAllowed()) {
                throw WorkRefusal.plansNeedFullInstallation(
                        project, Objects.requireNonNull(step), Objects.requireNonNull(command));
            }
        }

        /**
         * Refuses a plan read over every project unless this read permits it; the refusal names no
         * project.
         *
         * @throws WorkRefusal when plans are unavailable, naming the step or failure reason
         */
        public void requirePlans() {
            if (!plansAllowed()) {
                throw WorkRefusal.plansNeedFullInstallation(
                        Objects.requireNonNull(step), Objects.requireNonNull(command));
            }
        }

        private static void checked(final @Nullable String words) {
            if (words == null || words.isBlank()) {
                throw new IllegalArgumentException(
                        "The installation fact must name its reason or step.");
            }
        }
    }
}
