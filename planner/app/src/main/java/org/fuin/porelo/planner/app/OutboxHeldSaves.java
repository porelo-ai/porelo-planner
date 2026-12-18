package org.fuin.porelo.planner.app;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.RefusedEventResave;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A project's held saves over its outbox: the groups it tells with the story whose run saves each,
 * a window's group resent through the project's runner, a group dropped from the file, and a run's
 * group saved again by its run.
 */
final class OutboxHeldSaves implements HeldSaves {

    private static final Logger LOG = LoggerFactory.getLogger(OutboxHeldSaves.class);

    /**
     * The saves written on the call that the store stopped, which the outbox's file never held:
     * kept in memory for the newest {@link CommandOutbox#MOST_WRITTEN}, as long as the project's
     * outbox is open.
     */
    static final class StoppedOnCall {

        /** Each save's end, by its id, the oldest first. */
        private final Map<String, Stopped> ended = new LinkedHashMap<>();

        synchronized void put(final String group, final Stopped stopped) {
            ended.put(group, stopped);
            while (ended.size() > CommandOutbox.MOST_WRITTEN) {
                ended.remove(ended.keySet().iterator().next());
            }
        }

        synchronized java.util.Optional<Stopped> get(final String group) {
            return java.util.Optional.ofNullable(ended.get(group));
        }
    }

    private final CommandOutbox outbox;

    private final CommandRunner runner;

    private final RefusedEventResave runs;

    private final StoppedOnCall stoppedOnCall;

    private final @Nullable KeptKeys keys;

    /**
     * Keeps the saves of one project's outbox.
     *
     * @param outbox the project's outbox
     * @param runner the project's runner over that outbox, which sends a window's group again
     * @param runs the project's runs, through the adapter that takes a group saved again out of the
     *     outbox
     */
    OutboxHeldSaves(
            final CommandOutbox outbox, final CommandRunner runner, final RefusedEventResave runs) {
        this(outbox, runner, runs, new StoppedOnCall(), null);
    }

    /**
     * Keeps the saves of one project's outbox, with the saves written on the call it stopped.
     *
     * @param outbox the project's outbox
     * @param runner the project's runner over that outbox, which sends a window's group again
     * @param runs the project's runs, through the adapter that takes a group saved again out of the
     *     outbox
     * @param stoppedOnCall the project's saves written on the call that the store stopped
     * @param keys the keys callers gave the project's saves, or null for none
     */
    OutboxHeldSaves(
            final CommandOutbox outbox,
            final CommandRunner runner,
            final RefusedEventResave runs,
            final StoppedOnCall stoppedOnCall,
            final @Nullable KeptKeys keys) {
        this.outbox = outbox;
        this.runner = runner;
        this.runs = runs;
        this.stoppedOnCall = stoppedOnCall;
        this.keys = keys;
    }

    @Override
    public @Nullable KeptKeys keys() {
        return keys;
    }

    @Override
    public boolean wroteOnCall(
            final String group,
            final String revision,
            final List<String> items,
            final @Nullable SaveFailure stopped) {
        if (stopped != null) {
            stoppedOnCall.put(group, new Stopped(stopped, items));
            return true;
        }
        try {
            // Kept in the file as a group the runner wrote whole is, with no versions to judge by.
            outbox.keep(group, "", revision, items, Map.of());
            return true;
        } catch (final RuntimeException unkept) {
            LOG.warn(
                    "The save {} written on the call stands, but the outbox could not keep it: {}",
                    LogText.of(group),
                    LogText.of(String.valueOf(unkept.getMessage())));
            return false;
        }
    }

    @Override
    public java.util.Optional<Stopped> stopped(final String group) {
        return stoppedOnCall.get(group);
    }

    @Override
    public List<CommandOutbox.Group> groups() {
        return outbox.pending();
    }

    @Override
    public String window(final String group) {
        try {
            return outbox.window(group);
        } catch (final IllegalStateException gone) {
            // Ended, or another source's: no window's save to lay on a board.
            return "";
        }
    }

    @Override
    public java.util.Optional<CommandOutbox.Saved> written(final String group) {
        return outbox.saved(group);
    }

    @Override
    public java.util.Map<String, String> left(final String window) {
        return outbox.left(window);
    }

    @Override
    public java.util.Optional<List<String>> working(final String group) {
        return runner.working(group);
    }

    @Override
    public CommandOutcome resend(final String group) {
        return runner.resend(group);
    }

    @Override
    public CommandOutcome resendUntold(final String group, final java.time.Instant tried) {
        return runner.resendUntold(group, tried);
    }

    @Override
    public java.time.Clock clock() {
        return outbox.clock();
    }

    @Override
    public void landed(
            final String group,
            final String revision,
            final List<String> items,
            final List<CommandOutbox.Try> tries) {
        // Through the runner, so it never meets the group's run or a closing outbox.
        runner.landed(group, revision, items, tries);
    }

    @Override
    public void drop(final String group) {
        // Through the runner, so a drop never meets the group's run or a closing outbox.
        runner.drop(group);
    }

    @Override
    public RefusedEventResave runs() {
        return runs;
    }
}
