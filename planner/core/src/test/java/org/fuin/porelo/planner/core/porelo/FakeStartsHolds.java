package org.fuin.porelo.planner.core.porelo;

/** An in-memory {@link StartsHolds}: records each call, answers as scripted, else none standing. */
public final class FakeStartsHolds implements StartsHolds {

    private final Script<String, StartsHolds.Held> script =
            new Script<>(new StartsHolds.Held.None());

    private final java.util.ArrayDeque<PlanHolds.Usage> usages = new java.util.ArrayDeque<>();

    private PlanHolds.Usage usage = PlanHolds.Usage.NONE;

    /**
     * Sets what each next read finds of the agents' limits, one per read; the last stays.
     *
     * @param read the limits found by the reads to come, in order
     */
    public void usageOnReads(final PlanHolds.Usage... read) {
        usages.addAll(java.util.List.of(read));
    }

    @Override
    public PlanHolds.Usage usage() {
        return usage;
    }

    /**
     * @return the calls taken and the answers to script
     */
    public Script<String, StartsHolds.Held> script() {
        return script;
    }

    @Override
    public StartsHolds.Held read() {
        if (!usages.isEmpty()) {
            usage = usages.poll();
        }
        return script.answer("read");
    }
}
