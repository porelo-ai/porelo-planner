package org.fuin.porelo.planner.core.porelo;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    private final List<List<Object>> many = new ArrayList<>();

    /**
     * @return each lookup of several keys taken: the project, the keys and the instant read from
     */
    public synchronized List<List<Object>> manyCalls() {
        return List.copyOf(many);
    }

    @Override
    public synchronized Map<String, TaskLookup.Found> byCallerKeys(
            final String project, final Collection<String> callerKeys, final Instant since) {
        many.add(List.of(project, List.copyOf(callerKeys), since));
        final Map<String, TaskLookup.Found> answer = new LinkedHashMap<>();
        callerKeys.forEach(key -> answer.put(key, script.answer(List.of(project, key))));
        return answer;
    }

    @Override
    public TaskLookup.Found byCallerKey(final String project, final String callerKey) {
        return script.answer(List.of(project, callerKey));
    }
}
