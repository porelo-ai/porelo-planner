package org.fuin.porelo.planner.core.porelo;

import java.util.List;

/** An in-memory {@link TaskStops}: records each call, answers as scripted, else no answer. */
public final class FakeTaskStops implements TaskStops {

    private final Script<List<String>, TaskStops.Outcome> script =
            new Script<>(new TaskStops.Outcome.NoAnswer());

    /**
     * @return the calls taken and the answers to script
     */
    public Script<List<String>, TaskStops.Outcome> script() {
        return script;
    }

    @Override
    public TaskStops.Outcome stop(final String project, final String container) {
        return script.answer(List.of(project, container));
    }
}
