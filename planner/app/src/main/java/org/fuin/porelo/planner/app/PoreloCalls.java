package org.fuin.porelo.planner.app;

import java.time.Duration;
import java.util.Map;
import java.util.function.Predicate;
import org.fuin.porelo.contracts.base.WireRecord;
import org.fuin.porelo.contracts.http.CallFailedException;
import org.fuin.porelo.contracts.http.ContractException;
import org.fuin.porelo.contracts.http.ContractOperation;
import org.fuin.porelo.contracts.http.HttpClient;
import org.fuin.porelo.contracts.http.Limits;
import org.fuin.porelo.planner.core.TaskRecords;
import org.jspecify.annotations.Nullable;

/** The calls to porelod the planner makes, each through the generated client of its part. */
public interface PoreloCalls {

    /**
     * One call of a generated client.
     *
     * @param <A> its answer
     */
    @FunctionalInterface
    interface Ask<A extends WireRecord> {

        /**
         * Makes the call.
         *
         * @param porelod the connection to porelod
         * @param limits how long it may take
         * @return the answer
         * @throws CallFailedException when no whole answer came
         */
        A of(HttpClient porelod, Limits limits) throws CallFailedException;
    }

    /**
     * One call of a generated client that is answered more than once.
     *
     * @param <A> each answer
     */
    @FunctionalInterface
    interface Follow<A extends WireRecord> {

        /**
         * Makes the call.
         *
         * @param porelod the connection to porelod
         * @param limits how long it may take
         * @param more takes each answer others follow; {@code false} stops
         * @return the last answer, or null when the reader stopped
         * @throws CallFailedException when the answers broke off
         */
        @Nullable A of(HttpClient porelod, Limits limits, Predicate<HttpClient.Answered<A>> more)
                throws CallFailedException;
    }

    /**
     * Calls porelod once.
     *
     * @param <A> the answer
     * @param operation the call, for what is said of it
     * @param limit how long the answer may take, before the factor {@code services}
     * @param ask makes the call
     * @return the answer
     * @throws Refusal when porelod answers with an error
     * @throws TaskRecords.Unanswered when it does not answer
     */
    <A extends WireRecord> A call(ContractOperation operation, Duration limit, Ask<A> ask);

    /**
     * Follows a call's answers until the daemon ends them or the reader stops; waits as long as it
     * takes for each.
     *
     * @param <A> each answer
     * @param operation the call, for what is said of it
     * @param follow makes the call
     * @param reply takes each answer, the last too; {@code false} stops
     * @throws Refusal when porelod answers with an error
     * @throws TaskRecords.Unanswered when the connection breaks
     */
    <A extends WireRecord> void follow(
            ContractOperation operation, Follow<A> follow, Predicate<A> reply);

    /** An error porelod answered a call with. */
    final class Refusal extends TaskRecords.Unanswered {

        private static final long serialVersionUID = 1L;

        private final transient ContractException answer;

        /**
         * @param operation the call
         * @param answer the error porelod answered
         */
        public Refusal(final ContractOperation operation, final ContractException answer) {
            super("porelod refused " + operation.call() + " (" + answer.error() + ")", answer);
            this.answer = answer;
        }

        /**
         * @return the error itself, of the contract's own type where it names one
         */
        public ContractException answer() {
            return answer;
        }

        /**
         * @return the error's name
         */
        public String error() {
            return answer.error();
        }

        /**
         * @return its parameters
         */
        public Map<String, Object> parameters() {
            return answer.parameters();
        }
    }
}
