package org.fuin.porelo.planner.core.porelo;

/** An in-memory {@link StartsHolds}: records each call, answers as scripted, else none standing. */
public final class FakeStartsHolds implements StartsHolds {

    private final Script<String, StartsHolds.Held> script =
            new Script<>(new StartsHolds.Held.None());

    /**
     * @return the calls taken and the answers to script
     */
    public Script<String, StartsHolds.Held> script() {
        return script;
    }

    @Override
    public StartsHolds.Held read() {
        return script.answer("read");
    }
}
