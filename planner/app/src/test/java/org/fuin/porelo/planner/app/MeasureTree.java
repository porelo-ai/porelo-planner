package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.util.List;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedStores;

/**
 * What differs between the builds a measurement runs on, so one set of measuring classes compiles
 * on each. Each build holds one implementation, named {@code MeasureNewTree} or {@code
 * MeasureOldTree}.
 */
interface MeasureTree {

    /** One line a call wrote, and the thread that wrote it. */
    record Line(String thread, String text) {}

    /** The build's name in a table. */
    String name();

    /** Keeps the work record in the folder, as the planner does, its waits timed by the clock. */
    WorkRecord records(Path state, RealClock clock);

    /** The queues of a project's commands. */
    ProjectQueues queues();

    /**
     * The opener of the projects an adapter serves, over the tracker, what it holds aged by the
     * clock.
     */
    TrackedStores store(IssueTracker tracker, TokenSource tokens, RealClock clock);

    /** The filter that logs a call's phases, or null where the build has none. */
    jakarta.servlet.Filter callLog(RealClock clock);

    /** The lines the call log wrote since the last take; none where the build has no log. */
    List<Line> takeLines();

    /** Finds the build's implementation. */
    static MeasureTree current() {
        for (final String name : List.of("MeasureNewTree", "MeasureOldTree")) {
            try {
                return (MeasureTree)
                        Class.forName("org.fuin.porelo.planner.app." + name)
                                .getDeclaredConstructor()
                                .newInstance();
            } catch (final ClassNotFoundException e) {
                continue;
            } catch (final ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("No tree of this build is given");
    }
}
