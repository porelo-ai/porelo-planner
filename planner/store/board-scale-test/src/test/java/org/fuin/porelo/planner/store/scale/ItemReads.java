package org.fuin.porelo.planner.store.scale;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.fuin.porelo.acceptance.growth.Workload;

/**
 * Counts by JFR how often a run calls a method of the items it works on: the same on every machine,
 * whatever else runs there. A scan over what a run took out of the items, such as their ids, is not
 * seen.
 */
public final class ItemReads {

    /** The boards a run is counted at. */
    public static final int SMALL = 1000;

    /** Four times {@link #SMALL}. */
    public static final int LARGE = 4000;

    private ItemReads() {}

    /**
     * Counts the calls one run makes.
     *
     * @param items the classes whose methods are counted
     * @param recording the file the recording is written to
     * @param run the run, made once before without being counted
     * @return the calls
     */
    public static long of(final List<Class<?>> items, final Path recording, final Workload run)
            throws Exception {
        // What only a first run does is not counted.
        run.run();
        try (Recording counting = new Recording()) {
            counting.enable("jdk.MethodTiming")
                    .with(
                            "filter",
                            items.stream().map(Class::getName).collect(Collectors.joining(";")))
                    .with("period", "endChunk");
            counting.start();
            run.run();
            counting.stop();
            counting.dump(recording);
        }
        return RecordingFile.readAllEvents(recording).stream()
                .filter(event -> event.getEventType().getName().equals("jdk.MethodTiming"))
                .mapToLong(event -> event.getLong("invocations"))
                .sum();
    }

    /**
     * Whether the calls grow as the board does: a linear run calls 4 times as often at {@link
     * #LARGE} as at {@link #SMALL}, a quadratic one 16 times.
     *
     * @param small the calls at {@link #SMALL} issues
     * @param large the calls at {@link #LARGE} issues
     * @return false for no calls, fewer on the larger board, or over 5 times as many
     */
    public static boolean linear(final long small, final long large) {
        return small > 0 && large >= small && large <= 5 * small;
    }
}
