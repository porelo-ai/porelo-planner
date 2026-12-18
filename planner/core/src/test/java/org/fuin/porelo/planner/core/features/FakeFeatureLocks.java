package org.fuin.porelo.planner.core.features;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The computer's feature locks in memory: what is held and why, and every step in its order. */
public final class FakeFeatureLocks implements FeatureLocks {

    /** The reason each feature is held for now. */
    public final Map<Feature, String> held = new EnumMap<>(Feature.class);

    /** Every step, in its order. */
    public final List<String> steps = new ArrayList<>();

    /** What every try answers instead of a hold, or null while features can be held. */
    public @Nullable Outcome refusal;

    /** Run before each try, as what happens on the computer meanwhile. */
    public Runnable meanwhile = () -> {};

    @Override
    public synchronized Outcome hold(final Feature feature, final String why) {
        meanwhile.run();
        steps.add("hold " + feature.id());
        if (refusal != null) {
            return refusal;
        }
        if (held.put(feature, why) != null) {
            throw new AssertionError("A second hold of " + feature + " beside the first");
        }
        return new Held(
                new Hold() {
                    @Override
                    public void why(final String changed) {
                        held.put(feature, changed);
                    }

                    @Override
                    public void close() {
                        steps.add("let go " + feature.id());
                        held.remove(feature);
                    }
                });
    }
}
