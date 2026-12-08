package org.fuin.porelo.planner.core.porelo;

import java.util.List;

/** An in-memory {@link TaskLookup}: records each call, answers as scripted, else not found. */
public final class FakeTaskLookup implements TaskLookup {

    private final Script<List<String>, TaskLookup.Found> script =
            new Script<>(new TaskLookup.Found.NotFound());

    /**
     * @return the calls taken and the answers to script
     */
    public Script<List<String>, TaskLookup.Found> script() {
        return script;
    }

    @Override
    public TaskLookup.Found byCallerKey(final String project, final String callerKey) {
        return script.answer(List.of(project, callerKey));
    }
}
