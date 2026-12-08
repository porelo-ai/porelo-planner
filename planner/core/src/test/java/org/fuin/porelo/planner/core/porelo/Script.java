package org.fuin.porelo.planner.core.porelo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

/**
 * The calls a fake took and the answers it will give: the scripted ones in order, then the fallback
 * for every call after.
 *
 * @param <I> what a call carries
 * @param <O> what it answers
 */
public final class Script<I, O> {

    private final O fallback;
    private final Queue<O> scripted = new ArrayDeque<>();
    private final List<I> calls = new ArrayList<>();

    /**
     * @param fallback the answer once the scripted ones are used
     */
    public Script(final O fallback) {
        this.fallback = fallback;
    }

    /**
     * Scripts the answers of the next calls.
     *
     * @param answers each answer, in order
     */
    @SafeVarargs
    public final synchronized void then(final O... answers) {
        scripted.addAll(List.of(answers));
    }

    /**
     * Records a call and answers it.
     *
     * @param call what it carries
     * @return the next scripted answer, or the fallback
     */
    public synchronized O answer(final I call) {
        calls.add(call);
        final O next = scripted.poll();
        return next == null ? fallback : next;
    }

    /**
     * @return the calls taken, in order
     */
    public synchronized List<I> calls() {
        return List.copyOf(calls);
    }
}
