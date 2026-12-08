package org.fuin.porelo.planner.core.porelo;

import java.util.List;
import java.util.function.Predicate;

/** The projects Porelo lists on this machine for the person. */
public interface PoreloProjects {

    /**
     * Reads the list once.
     *
     * @return every project Porelo lists
     * @throws org.fuin.porelo.planner.core.TaskRecords.Unanswered when Porelo does not answer
     */
    List<PoreloProject> list();

    /**
     * Follows the list: takes it whole on each change until the taker answers false or Porelo ends
     * the stream.
     *
     * @param taker takes each whole list; false stops
     * @throws org.fuin.porelo.planner.core.TaskRecords.Unanswered when the connection breaks
     */
    void watch(Predicate<List<PoreloProject>> taker);

    /**
     * One project of Porelo's list.
     *
     * @param name the project's name
     * @param host which host carries it
     * @param hostedHere whether this machine is that host, as Porelo says; never read from the
     *     host's state
     * @param repository the project's own repository's clone URL, or blank when Porelo names none
     *     yet
     */
    record PoreloProject(String name, Host host, boolean hostedHere, String repository) {
        /** Refuses a blank name. */
        public PoreloProject {
            if (name.isBlank()) {
                throw new IllegalArgumentException("A project names no name");
            }
        }
    }

    /** Which host carries a project: one named, none, or not said yet; never an empty name. */
    sealed interface Host {
        /**
         * A host Porelo's list names.
         *
         * @param name the host's name, not blank
         */
        record Named(String name) implements Host {
            /** Refuses a blank name, which would read as none. */
            public Named {
                if (name.isBlank()) {
                    throw new IllegalArgumentException("A host names no name");
                }
            }
        }

        /** Porelo says the project has no host. */
        record None() implements Host {}

        /** Porelo has not said which host carries it. */
        record Unknown() implements Host {}
    }
}
