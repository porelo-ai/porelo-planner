package org.fuin.porelo.planner.core.porelo;

import java.util.List;

/** An in-memory {@link TaskResults}: records each call, answers as scripted, else no answer. */
public final class FakeTaskResults implements TaskResults {

    private final Script<List<String>, TaskResults.Result> script =
            new Script<>(new TaskResults.Result.NoAnswer());

    /**
     * @return the calls taken and the answers to script
     */
    public Script<List<String>, TaskResults.Result> script() {
        return script;
    }

    @Override
    public TaskResults.Result of(final String project, final String container) {
        return script.answer(List.of(project, container));
    }
}
