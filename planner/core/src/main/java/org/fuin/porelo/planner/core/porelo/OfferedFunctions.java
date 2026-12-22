package org.fuin.porelo.planner.core.porelo;

import java.util.Set;
import org.jspecify.annotations.Nullable;

/** Which functions of its contract this machine's Porelo offers now. */
@FunctionalInterface
public interface OfferedFunctions {

    /** Nothing is said of the functions, so nothing is held back for one. */
    OfferedFunctions UNSAID = () -> null;

    /**
     * Asks anew; it may wait for the answer, so it is never called under the work record's lock.
     *
     * @return the functions by the contract's names, or null where Porelo did not say
     */
    @Nullable Set<String> read();
}
