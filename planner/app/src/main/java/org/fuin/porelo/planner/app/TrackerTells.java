package org.fuin.porelo.planner.app;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Traces;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Delivers what the tracker tells, the one place that calls a listener. Each project has a queue of
 * its own, told by one thread at a time in the order it happened, so a listener that hangs or
 * throws holds up no save, no read, no close and no other project. Two tells of one kind next to
 * each other become one.
 */
final class TrackerTells {

    private static final Logger LOG = LoggerFactory.getLogger(TrackerTells.class);

    private final List<TrackerListener> listeners = new CopyOnWriteArrayList<>();

    private final Map<String, Line> lines = new ConcurrentHashMap<>();

    private final Consumer<Runnable> starts;

    /** What is told. */
    private enum Kind {
        /** A project was opened, opened anew or left. */
        OPENED_OR_LEFT,
        /** Saves ended. */
        SAVES,
        /** A board was read. */
        BOARD,
        /** A window began to follow a project, or the last one left. */
        FOLLOWED
    }

    /** One tell, with the board for one that was read, and whether a window follows. */
    private record Tell(Kind kind, @Nullable Board read, boolean by) {}

    /** One project's tells not delivered yet; guarded by itself. */
    private static final class Line {

        private final Deque<Tell> waiting = new ArrayDeque<>();

        private boolean delivering;

        private boolean left;
    }

    private TrackerTells(final Consumer<Runnable> starts) {
        this.starts = starts;
    }

    /** Delivers on a thread of each project's own, started while it has something to tell. */
    static TrackerTells aside() {
        return new TrackerTells(
                tells ->
                        Thread.ofVirtual()
                                .name("planner-tracker-tells")
                                .start(Traces.passing("planner.tells", tells)));
    }

    /** Delivers on the thread that tells. */
    static TrackerTells atOnce() {
        return new TrackerTells(Runnable::run);
    }

    /**
     * Tells a listener from now on.
     *
     * @param listener is told
     */
    void to(final TrackerListener listener) {
        listeners.add(listener);
    }

    /** Tells that the project was opened, opened anew or is no longer given. */
    void openedOrLeft(final String project) {
        tell(project, new Tell(Kind.OPENED_OR_LEFT, null, false));
    }

    /** Tells that saves of the project ended or stopped. */
    void savesEnded(final String project) {
        tell(project, new Tell(Kind.SAVES, null, false));
    }

    /** Tells the board read of the project. */
    void boardRead(final String project, final Board board) {
        tell(project, new Tell(Kind.BOARD, board, false));
    }

    /** Tells whether a window follows the project. */
    void followed(final String project, final boolean by) {
        tell(project, new Tell(Kind.FOLLOWED, null, by));
    }

    /** Drops what is still to be told of a project that left, waiting for no listener. */
    void left(final String project) {
        final @Nullable Line line = lines.remove(project);
        if (line != null) {
            synchronized (line) {
                line.left = true;
                line.waiting.clear();
            }
        }
    }

    private void tell(final String project, final Tell tell) {
        final Line line = lines.computeIfAbsent(project, any -> new Line());
        synchronized (line) {
            final @Nullable Tell last = line.waiting.peekLast();
            if (last != null && last.kind() == tell.kind()) {
                line.waiting.removeLast();
            }
            line.waiting.addLast(tell);
            if (line.delivering) {
                return;
            }
            line.delivering = true;
        }
        try {
            starts.accept(() -> deliver(project, line));
        } catch (final RuntimeException | Error none) {
            // The system gives no thread now: the next tell starts one for what waits.
            synchronized (line) {
                line.delivering = false;
            }
            LOG.warn("Project {} is told later: {}", LogText.of(project), why(none));
        }
    }

    private void deliver(final String project, final Line line) {
        while (true) {
            final Tell next;
            synchronized (line) {
                final @Nullable Tell waiting = line.waiting.pollFirst();
                if (waiting == null || line.left) {
                    line.delivering = false;
                    return;
                }
                next = waiting;
            }
            for (final TrackerListener listener : listeners) {
                try {
                    final @Nullable Board read = next.read();
                    if (read != null) {
                        listener.boardRead(project, read);
                    } else if (next.kind() == Kind.SAVES) {
                        listener.savesEnded(project);
                    } else if (next.kind() == Kind.FOLLOWED) {
                        listener.followed(project, next.by());
                    } else {
                        listener.openedOrLeft(project);
                    }
                } catch (final RuntimeException | Error failed) {
                    LOG.warn(
                            "A listener of project {} failed: {}",
                            LogText.of(project),
                            why(failed));
                }
            }
        }
    }

    private static String why(final Throwable failed) {
        return LogText.of(String.valueOf(failed));
    }
}
