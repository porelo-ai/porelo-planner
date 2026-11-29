package org.fuin.porelo.planner.core.query;

/** Counts how often a predicate was tested against a row, so a bound is asserted by count. */
final class Counter {

    private long tests;

    void count() {
        tests++;
    }

    long tests() {
        return tests;
    }
}
