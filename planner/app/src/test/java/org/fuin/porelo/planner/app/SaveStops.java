package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Stops the planner of a {@link WritePathRig} after one durable step of a save: the project's files
 * are put back as they stood right after that step, with the tracker as the step left it, and the
 * project is opened on them.
 */
final class SaveStops {

    /** The durable steps of a save, in their order. */
    enum Step {
        /** The work record notes the save; nothing of it is in the outbox. */
        NOTE,
        /** The outbox holds the save's commands, none begun. */
        ENTRY,
        /** The commands are begun; nothing of them reached the tracker. */
        BEGIN,
        /** The tracker wrote them; its answer was not kept. */
        SEND,
        /** The outbox keeps the answer; the work record does not. */
        ANSWER
    }

    /** The planner stopped, which nothing on the way catches. */
    private static final class Stopped extends Error {
        private static final long serialVersionUID = 1L;
    }

    private static final String RECORD = "work.json";

    private final WritePathRig rig;

    private final Path state;

    /** Tells the write the stop is at, the first by default. */
    private final Predicate<StandInTracker.Request> at;

    SaveStops(final WritePathRig rig, final Path state) {
        this(rig, state, StandInTracker.Request::write);
    }

    SaveStops(
            final WritePathRig rig, final Path state, final Predicate<StandInTracker.Request> at) {
        this.rig = rig;
        this.state = state;
        this.at = at;
    }

    /**
     * Runs the call up to the step, stops the planner there and starts it again.
     *
     * @param call the call, which makes one save of one write to the tracker
     * @param step the last step that happened
     */
    void after(final WritePathRig.Call call, final Step step) throws Exception {
        after(call, step, () -> {});
    }

    /** As {@link #after(WritePathRig.Call, Step)}, with what happens while the planner is off. */
    void after(final WritePathRig.Call call, final Step step, final Runnable meanwhile)
            throws Exception {
        final Map<Path, byte[]> before = files();
        final AtomicReference<Map<Path, byte[]>> queued = new AtomicReference<>();
        final AtomicReference<Map<Path, byte[]>> begun = new AtomicReference<>();
        rig.atCall =
                method -> {
                    if (method.equals("judgment") && begun.get() == null) {
                        // Of several saves the one the stop is at.
                        queued.set(files());
                    }
                };
        rig.tracker.gate(
                request -> {
                    if (at.test(request) && begun.compareAndSet(null, files())) {
                        if (step.compareTo(Step.SEND) < 0) {
                            throw new Stopped();
                        }
                    }
                });
        try {
            call.run();
        } catch (final jakarta.servlet.ServletException | RuntimeException | Stopped cutShort) {
            // What the caller was told is lost with the planner.
        }
        rig.atCall = method -> {};
        rig.tracker.gate(null);
        final Map<Path, byte[]> answered = files();
        if (queued.get() == null || begun.get() == null) {
            throw new AssertionError("The call made no save: " + queued + ", " + begun);
        }
        rig.end();
        final Map<Path, byte[]> left =
                new TreeMap<>(
                        switch (step) {
                            case NOTE -> before;
                            case ENTRY -> queued.get();
                            case BEGIN, SEND -> begun.get();
                            case ANSWER -> answered;
                        });
        // The record is written once before the outbox takes the save, and then at its end alone.
        left.keySet().removeIf(SaveStops::record);
        begun.get()
                .forEach(
                        (path, bytes) -> {
                            if (record(path)) {
                                left.put(path, bytes);
                            }
                        });
        put(left);
        meanwhile.run();
        rig.tracker.take();
        rig.start();
    }

    private static boolean record(final Path path) {
        return path.endsWith(RECORD);
    }

    private Map<Path, byte[]> files() {
        final Map<Path, byte[]> read = new TreeMap<>();
        try (Stream<Path> all = Files.walk(state)) {
            for (final Path path : all.filter(Files::isRegularFile).toList()) {
                read.put(path, Files.readAllBytes(path));
            }
        } catch (final IOException failed) {
            throw new UncheckedIOException(failed);
        }
        return read;
    }

    /** Leaves the files given alone in the state folder; one is written over in place. */
    private void put(final Map<Path, byte[]> files) throws IOException {
        for (final Path path : files().keySet()) {
            if (!files.containsKey(path)) {
                Files.delete(path);
            }
        }
        for (final Map.Entry<Path, byte[]> each : files.entrySet()) {
            final boolean made = Files.notExists(each.getKey());
            Files.write(each.getKey(), each.getValue());
            if (made) {
                Files.setPosixFilePermissions(
                        each.getKey(),
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
        }
    }
}
