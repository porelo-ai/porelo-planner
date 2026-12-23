package org.fuin.porelo.planner.app;

import java.util.function.Function;
import java.util.regex.Pattern;
import org.fuin.porelo.contracts.http.ClientCall;
import org.fuin.porelo.contracts.http.ClientTracer;
import org.fuin.porelo.contracts.http.ContractOperation;
import org.fuin.porelo.contracts.http.TraceContext;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;

/**
 * Tells each call the planner makes of a contract as a client's step, named by the contract's
 * service and operation.
 */
final class ClientSpans {

    private static final String ISSUES =
            org.fuin.porelo.contracts.adapter.issues.Operation.EXECUTE.contract();

    private static final Pattern WORD = Pattern.compile("[A-Za-z]{1,64}");

    /** What stands for a name that is none. */
    private static final String OTHER = "_OTHER";

    private ClientSpans() {}

    /**
     * Tells one call of porelod.
     *
     * @param operation the call
     * @param call makes it; it may name the refusal porelod answered
     * @param <T> what it answers
     * @return what it answered
     */
    static <T extends @Nullable Object> T porelod(
            final ContractOperation operation, final Function<Traces.Step, T> call) {
        return Traces.during(
                Traces.Kind.PORELOD,
                name(operation),
                step -> {
                    begun(step, operation);
                    return call.apply(step);
                });
    }

    /**
     * Begins a call of porelod that is answered more than once, ended by whoever makes it once its
     * first answer came: a list followed for hours would else be told when it ends.
     *
     * @param operation the call
     * @return the step
     */
    static Traces.Step following(final ContractOperation operation) {
        final Traces.Step step = Traces.begin(Traces.Kind.PORELOD, name(operation));
        begun(step, operation);
        return step;
    }

    /**
     * Has the calls of a client that are told here already carry the step under way.
     *
     * @return the client's tracer
     */
    static ClientTracer told() {
        return operation -> new Carried(Traces.none(), trace());
    }

    /**
     * Has the calls of an adapter's client carry the step under way: a call of its issues is told
     * by the store, which knows what it asked for; any other, as the adapter's description, here.
     *
     * @return the client's tracer
     */
    static ClientTracer adapter() {
        return operation -> {
            if (ISSUES.equals(operation.contract())) {
                return new Carried(Traces.none(), trace());
            }
            final Traces.Step step = Traces.begin(Traces.Kind.ADAPTER, name(operation));
            begun(step, operation);
            return new Carried(step, trace());
        };
    }

    /**
     * Answers an error's name the other side of a call chose, which may be anything, as it may
     * leave.
     *
     * @param error the name it answered
     * @return the name when it is one word of letters, else the word for any other
     */
    static String word(final String error) {
        return WORD.matcher(error).matches() ? error : OTHER;
    }

    private static @Nullable TraceContext trace() {
        final String parent = Traces.environment().get("TRACEPARENT");
        return parent == null ? null : new TraceContext(parent, null);
    }

    /**
     * A call that names its step to who answers it.
     *
     * @param step ended with the call
     * @param trace where it goes on, or null when nothing is sent
     */
    private record Carried(Traces.Step step, @Nullable TraceContext trace) implements ClientCall {

        @Override
        public void ended(final @Nullable String error) {
            if (error != null) {
                step.failed(word(error));
            }
            step.close();
        }
    }

    private static String name(final ContractOperation operation) {
        return operation.contract() + "/" + operation.call();
    }

    private static void begun(final Traces.Step step, final ContractOperation operation) {
        step.says(Traces.Fact.SERVICE, operation.contract());
        step.says(Traces.Fact.METHOD, operation.call());
    }
}
