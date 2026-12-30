package org.fuin.porelo.planner.app;

import java.util.List;

/** Says which lines a project's {@code project.yml} lacks, whatever store reads the file. */
@FunctionalInterface
public interface ProjectFileLacks {

    /**
     * Reads the file anew and names what it lacks for a service's tools.
     *
     * @param service the service's name
     * @param tools the tools' names
     * @return the lines to add, none when the file names all of them
     */
    List<String> lines(String service, List<String> tools);
}
