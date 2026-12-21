package org.fuin.porelo.planner.analysis;

import java.util.Map;

/**
 * The versions of the stories and issues the person saw when starting an analysis.
 *
 * @param versions the version of each story and issue seen, by its id
 */
public record Seen(Map<String, String> versions) {

    /** Keeps the versions as they are. */
    public Seen {
        versions = Map.copyOf(versions);
    }
}
