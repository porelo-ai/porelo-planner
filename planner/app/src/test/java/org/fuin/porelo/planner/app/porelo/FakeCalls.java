package org.fuin.porelo.planner.app.porelo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.TaskRecords;

/** Calls to porelod that answer from a function and remember what they were asked. */
final class FakeCalls extends ScriptedPorelo {

    final List<String> asked = java.util.Collections.synchronizedList(new ArrayList<>());

    private final Function<String, Map<String, Object>> answers;

    private final boolean exact;

    FakeCalls(final Function<String, Map<String, Object>> answers) {
        this(answers, false);
    }

    /** Calls whose answers go out as given, so that one can lack what the contract requires. */
    FakeCalls(final Function<String, Map<String, Object>> answers, final boolean exact) {
        this.answers = answers;
        this.exact = exact;
    }

    @Override
    protected boolean exact() {
        return exact;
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
}
