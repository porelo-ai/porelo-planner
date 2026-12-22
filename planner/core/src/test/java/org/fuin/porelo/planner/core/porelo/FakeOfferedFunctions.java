package org.fuin.porelo.planner.core.porelo;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** An in-memory {@link OfferedFunctions}: counts each ask and answers what the test set. */
public final class FakeOfferedFunctions implements OfferedFunctions {

    private volatile @Nullable Set<String> offered = all();

    private int asks;

    private static Set<String> all() {
        final Set<String> all = new LinkedHashSet<>(NeededFunctions.EVERY_RUN);
        all.add(NeededFunctions.CONVERSATION);
        all.add(NeededFunctions.FILES);
        return all;
    }

    /**
     * Offers every function but those named.
     *
     * @param missing the functions not offered
     */
    public void lacks(final String... missing) {
        final Set<String> left = all();
        left.removeAll(Arrays.asList(missing));
        offered = left;
    }

    /** Answers nothing from now on. */
    public void silent() {
        offered = null;
    }

    /**
     * @return how often it was asked
     */
    public synchronized int asks() {
        return asks;
    }

    @Override
    public synchronized @Nullable Set<String> read() {
        asks++;
        return offered;
    }
}
