package org.fuin.porelo.planner.core.work;

import java.util.List;

/** The work call saves its offers without entering work or changing the revision. */
public record Order(String revision, List<Offered> tasks) {
    /** Keeps the returned offer set immutable. */
    public Order {
        tasks = List.copyOf(tasks);
    }
}
