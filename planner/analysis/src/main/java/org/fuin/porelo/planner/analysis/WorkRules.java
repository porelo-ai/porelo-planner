package org.fuin.porelo.planner.analysis;

import org.jspecify.annotations.Nullable;

/** The port through which an analysis reads the work rules, implemented outside the module. */
public interface WorkRules {

    /**
     * What the work rules give an analysis now.
     *
     * @return the rules
     */
    Rules analysis();

    /**
     * The project's own repository, where its settings live and no task works; read only when an
     * analysis is made, as it reads the board.
     *
     * @return its name, or null where it is not known
     */
    @Nullable String own();
}
