package org.fuin.porelo.planner.analysis;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/** The port through which an analysis reads its stories, implemented outside the module. */
public interface Board {

    /**
     * Reads stories with their issues as the board holds them now.
     *
     * @param stories the stories' ids
     * @return the stories, in the order asked
     * @throws AnalysisRefusal where a story is not on the board
     */
    List<Story> stories(List<String> stories);

    /**
     * Which of these issues the board holds as closed now.
     *
     * @param issues the issues' ids
     * @return those closed; an issue the board does not hold is none of them
     */
    Set<String> closed(Collection<String> issues);
}
