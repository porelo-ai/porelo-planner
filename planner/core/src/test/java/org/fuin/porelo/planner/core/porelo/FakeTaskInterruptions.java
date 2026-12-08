package org.fuin.porelo.planner.core.porelo;

import java.util.List;

/**
 * An in-memory {@link TaskInterruptions}: records each call, answers as scripted, else not
 * interrupted.
 */
public final class FakeTaskInterruptions implements TaskInterruptions {

    private final Script<List<String>, TaskInterruptions.Read> script =
            new Script<>(new TaskInterruptions.Read.NotInterrupted());

    /**
     * @return the calls taken and the answers to script
     */
    public Script<List<String>, TaskInterruptions.Read> script() {
        return script;
    }

    @Override
    public TaskInterruptions.Read of(final String project, final String container) {
        return script.answer(List.of(project, container));
    }
}
