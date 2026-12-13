package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import org.fuin.porelo.planner.app.PoreloCalls;
import org.fuin.porelo.planner.core.TaskRecords;

/** Calls to porelod that answer from a function and remember what they were asked. */
final class FakeCalls implements PoreloCalls {

    final List<String> asked = java.util.Collections.synchronizedList(new ArrayList<>());

    private final Function<String, Map<String, Object>> answers;

    FakeCalls(final Function<String, Map<String, Object>> answers) {
        this.answers = answers;
    }

    /** Calls that do not answer. */
    static FakeCalls silent() {
        return new FakeCalls(
                method -> {
                    throw new TaskRecords.Unanswered("porelod does not answer " + method);
                });
    }

    @Override
    public Map<String, Object> call(
            final String method, final Map<String, Object> parameters, final Duration limit) {
        asked.add(method + " " + parameters);
        return answers.apply(method);
    }

    @Override
    public void follow(
            final String method,
            final Map<String, Object> parameters,
            final Predicate<Map<String, Object>> reply) {
        throw new UnsupportedOperationException("not followed here");
    }
}
