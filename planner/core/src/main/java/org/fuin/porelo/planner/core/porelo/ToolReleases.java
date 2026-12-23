package org.fuin.porelo.planner.core.porelo;

import java.util.List;
import org.fuin.porelo.planner.core.ServerTools;
import org.jspecify.annotations.Nullable;

/** Asks Porelo whether a project releases what a role's tasks are to get of its servers. */
@FunctionalInterface
public interface ToolReleases {

    /** What Porelo said. */
    sealed interface Answer {

        /** The project releases all of it. */
        record Released() implements Answer {}

        /**
         * The project does not release it.
         *
         * @param server the server
         * @param entry the first entry not released, or null where the project does not list the
         *     server
         */
        record NotReleased(String server, @Nullable String entry) implements Answer {}

        /**
         * It was not judged, which is never a yes.
         *
         * @param reason why, in words for the person
         */
        record NotJudged(String reason) implements Answer {}
    }

    /**
     * Asks anew; it may wait for the answer, so it is never called under the work record's lock.
     *
     * @param project the project's name
     * @param tools what the role's tasks are to get, never empty
     * @return what Porelo said
     */
    Answer judged(String project, List<ServerTools> tools);
}
