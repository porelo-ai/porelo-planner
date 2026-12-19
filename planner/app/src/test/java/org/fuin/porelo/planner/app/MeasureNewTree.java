package org.fuin.porelo.planner.app;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.tracker.TrackerStore;
import org.slf4j.LoggerFactory;

/** The build after the write-path changes: its calls log phases. */
final class MeasureNewTree implements MeasureTree {

    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    MeasureNewTree() {
        lines.start();
        ((Logger) LoggerFactory.getLogger(CallLog.class)).addAppender(lines);
    }

    @Override
    public String name() {
        return "after (phases logged)";
    }

    @Override
    public WorkRecord records(final Path state, final RealClock clock) {
        return new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), clock::planned);
    }

    @Override
    public ProjectQueues queues() {
        return new RunnerQueues(java.time.Clock.systemUTC());
    }

    @Override
    public TrackedStores store(
            final IssueTracker tracker, final TokenSource tokens, final RealClock clock) {
        return StoreConfiguration.adapters(
                StoreConfiguration.tokenHold(tokens, TrackerStore.HOLD_BOUND, clock::planned),
                adapter -> (access, board) -> tracker,
                Duration.ofMinutes(2),
                opener ->
                        clock.factor() == 1
                                ? opener.timed(clock::planned)
                                // The refresh of what is held sleeps in real time, so beside
                                // shortened times it would come late: a save asks by itself.
                                : opener.timed(clock::planned).refreshing(refresh -> {}));
    }

    @Override
    public jakarta.servlet.Filter callLog(final RealClock clock) {
        // As the planner's own filters: the call's log around the hold of its saves.
        final CallLog log = new CallLog(clock::planned);
        final SaveHolds holds = new SaveHolds(clock::planned);
        return (request, response, chain) ->
                log.doFilter(request, response, (in, out) -> holds.doFilter(in, out, chain));
    }

    @Override
    public List<Line> takeLines() {
        synchronized (lines.list) {
            final List<Line> taken = new ArrayList<>();
            for (final ILoggingEvent each : lines.list) {
                taken.add(new Line(each.getThreadName(), each.getFormattedMessage()));
            }
            lines.list.clear();
            return taken;
        }
    }
}
