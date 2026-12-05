package org.fuin.porelo.planner.core.work;

import java.util.List;
import org.fuin.porelo.planner.store.Board;

/** A report or reading choice returns the current run and only its valid follow-up offers. */
public record Answer(String revision, Run work, List<Offered> tasks, Board board) {
    /** Keeps the returned offer set immutable. */
    public Answer {
        tasks = List.copyOf(tasks);
    }
}
