package org.fuin.porelo.planner.analysis;

/** The port through which an analysis reads the work rules, implemented outside the module. */
public interface WorkRules {

    /**
     * What the work rules give an analysis now.
     *
     * @return the rules
     */
    Rules analysis();
}
