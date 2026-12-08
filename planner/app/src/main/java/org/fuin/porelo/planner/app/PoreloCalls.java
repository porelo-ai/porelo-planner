package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.Map;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.TaskRecords;

/** The calls to porelod the planner makes. */
public interface PoreloCalls {

    /**
     * Calls a method once.
     *
     * @param method the method's name within Porelo's interface
     * @param parameters the parameters
     * @param limit how long the answer may take, before the factor {@code services}
     * @return the answer's members
     * @throws Refusal when porelod answers with an error
     * @throws TaskRecords.Unanswered when it does not answer
     */
    Map<String, Object> call(String method, Map<String, Object> parameters, Duration limit);

    /**
     * Follows a method's replies until the daemon ends them or the reader stops; waits as long as
     * it takes for each.
     *
     * @param method the method's name within Porelo's interface
     * @param parameters the parameters
     * @param reply takes each reply; {@code false} stops
     * @throws Refusal when porelod answers with an error
     * @throws TaskRecords.Unanswered when the connection breaks
     */
    void follow(
            String method, Map<String, Object> parameters, Predicate<Map<String, Object>> reply);

    /** An error porelod answered a call with. */
    final class Refusal extends TaskRecords.Unanswered {

        private static final long serialVersionUID = 1L;

        private final String error;

        private final transient Map<String, Object> parameters;

        /**
         * @param method the method called
         * @param error the error's name, without Porelo's interface
         * @param parameters its parameters, for fixed names alone
         * @param cause the wire's exception
         */
        public Refusal(
                final String method,
                final String error,
                final Map<String, Object> parameters,
                final Throwable cause) {
            super("porelod refused " + method + " (" + error + ")", cause);
            this.error = error;
            this.parameters = parameters;
        }

        /**
         * @return the error's name
         */
        public String error() {
            return error;
        }

        /**
         * @return its parameters
         */
        public Map<String, Object> parameters() {
            return parameters;
        }
    }
}
