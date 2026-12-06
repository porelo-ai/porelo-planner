package org.fuin.porelo.planner.app;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import org.fuin.porelo.planner.store.TokenSource;
import org.fuin.porelo.planner.store.TrackedStores;
import org.fuin.porelo.planner.store.tracker.GitHubStoreOpener;
import org.fuin.porelo.planner.store.tracker.StoreTime;
import org.fuin.porelo.planner.store.tracker.TrackerStore;
import org.fuin.porelo.wire.LimitFactors;
import org.slf4j.LoggerFactory;

/** The build after the write-path changes: its store takes a time, and its calls log phases. */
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
    public WorkRecord records(final Path state) {
        return new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), System::nanoTime);
    }

    @Override
    public ProjectQueues queues() {
        return new RunnerQueues(java.time.Clock.systemUTC());
    }

    @Override
    public TrackedStores store(
            final StandInGitHub github,
            final TokenSource tokens,
            final Executor beside,
            final double factor) {
        final StoreTime time =
                new StoreTime(
                        StoreTime.SYSTEM.clock(),
                        System::nanoTime,
                        wait -> new RealClock(factor).pass(wait),
                        StoreTime.SYSTEM.lanes());
        return StoreConfiguration.github(
                WritePathRig.forgeOf(github),
                StoreConfiguration.tokenHold(tokens, TrackerStore.HOLD_BOUND, System::nanoTime),
                beside,
                time,
                Duration.ofMinutes(1),
                LimitFactors.DEFAULT,
                null,
                GitHubStoreOpener.REFRESHES);
    }

    @Override
    public jakarta.servlet.Filter callLog() {
        // As the planner's own filters: the call's log around the hold of its saves.
        final CallLog log = new CallLog(System::nanoTime);
        final SaveHolds holds = new SaveHolds(System::nanoTime);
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
