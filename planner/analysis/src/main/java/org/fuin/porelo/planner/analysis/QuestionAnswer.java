package org.fuin.porelo.planner.analysis;

import org.jspecify.annotations.Nullable;

/**
 * The person's answer to one question: a choice, own words, or both.
 *
 * @param question the question's key, as the view names it
 * @param choice the id of the choice taken, or null
 * @param words the person's own words, or null
 */
public record QuestionAnswer(String question, @Nullable String choice, @Nullable String words) {

    /** Refuses an answer with neither a choice nor words. */
    public QuestionAnswer {
        if (choice == null && (words == null || words.isBlank())) {
            throw new IllegalArgumentException("An answer takes a choice, own words or both.");
        }
    }
}
