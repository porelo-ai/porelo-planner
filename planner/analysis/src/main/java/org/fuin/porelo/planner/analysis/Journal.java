package org.fuin.porelo.planner.analysis;

import java.util.List;

/**
 * The port that keeps each analysis's events, so a restart reads them; implemented outside the
 * module.
 */
public interface Journal {

    /**
     * Appends one event to an analysis's journal.
     *
     * @param analysis the analysis's id
     * @param event the event
     */
    void append(String analysis, Event event);

    /**
     * The ids of every analysis the journal holds.
     *
     * @return the ids
     */
    List<String> analyses();

    /**
     * An analysis's events, in the order they were appended.
     *
     * @param analysis the analysis's id
     * @return the events
     */
    List<Event> events(String analysis);

    /**
     * A point as the journal writes it: the same text for the same content, also after a restart.
     *
     * @param point the point
     * @return its text
     */
    String text(Result.Point point);

    /**
     * A question to the person as the journal writes it: the same text for the same content, also
     * after a restart.
     *
     * @param question the question
     * @return its text
     */
    String text(Result.Question question);
}
