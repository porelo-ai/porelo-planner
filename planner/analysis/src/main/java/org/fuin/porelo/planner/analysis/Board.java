package org.fuin.porelo.planner.analysis;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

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
     * Stories and what the project's finished issues took, all of one read of the board.
     *
     * @param stories the stories, in the order asked
     * @param taken what finished issues took, for every issue of the stories and every repository
     *     an issue can be filed in
     */
    record Measured(List<Story> stories, Taken taken) {

        /** Keeps its list as it is. */
        public Measured {
            stories = List.copyOf(stories);
        }
    }

    /**
     * Reads stories as {@link #stories} does, with what the project's finished issues took.
     *
     * @param stories the stories' ids
     * @return both, of one read
     * @throws AnalysisRefusal where a story is not on the board
     */
    Measured measured(List<String> stories);

    /**
     * Which of these issues the board holds as closed now.
     *
     * @param issues the issues' ids
     * @return those closed; an issue the board does not hold is none of them
     */
    Set<String> closed(Collection<String> issues);

    /**
     * Whether words stand under the Open questions of an issue's text as one whole list entry or
     * paragraph. Only the blanks between the words and the entry's list mark may differ.
     *
     * @param text the issue's text
     * @param words the words
     * @return true where they do
     */
    boolean standsOpen(String text, String words);

    /**
     * Why the board would refuse a proposed new issue, asked when its agent gives it, so the agent
     * mends it and not the person who accepts it.
     *
     * @param proposal the proposal of a new issue
     * @return the board's words, or null where it takes the issue
     */
    @Nullable String refusal(Result.Proposal proposal);
}
