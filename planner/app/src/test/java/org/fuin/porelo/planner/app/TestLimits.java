package org.fuin.porelo.planner.app;

import org.fuin.porelo.wire.LimitFactors;

/**
 * The limit factors a test run is given, read as the planner reads its own: a test that asserts a
 * time limit follows the machine's factor, so a loaded build box passes it as an idle laptop does,
 * while the gap the limit stands for keeps its meaning.
 */
final class TestLimits {

    /** The system property the build passes the factors in, in LimitFactors' own form. */
    static final String PROPERTY = "planner.test.limits";

    private TestLimits() {}

    /**
     * The factors this run was given.
     *
     * @return the default factors when the property is unset or blank, else the property's factors;
     *     an unreadable value throws LimitFactors' own error instead of falling back to the
     *     default, so a mistyped factor fails the run loudly
     */
    static LimitFactors given() {
        final String line = System.getProperty(PROPERTY, "").strip();
        return line.isEmpty() ? LimitFactors.DEFAULT : LimitFactors.parse(line);
    }
}
