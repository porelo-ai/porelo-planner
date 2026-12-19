package org.fuin.porelo.planner.app;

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

    private final CommandOutbox outbox;

    private final CommandRunner runner;

    private final RefusedEventResave runs;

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
        this(outbox, runner, runs, null);
    }

    /**
     * Keeps the saves of one project's outbox, with the keys its callers gave them.
     *
     * @param outbox the project's outbox
     * @param runner the project's runner over that outbox, which sends a window's group again
     * @param runs the project's runs, through the adapter that takes a group saved again out of the
     *     outbox
     * @param keys the keys callers gave the project's saves, or null for none
     */
    OutboxHeldSaves(
            final CommandOutbox outbox,
            final CommandRunner runner,
            final RefusedEventResave runs,
            final @Nullable KeptKeys keys) {
        this.outbox = outbox;
        this.runner = runner;
        this.runs = runs;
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
        try {
            if (stopped != null) {
                outbox.keepStopped(group, revision, items, CommandOutbox.Why.of(stopped));
                return true;
            }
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
        return outbox.saved(group)
                .filter(CommandOutbox.Saved::stopped)
                .map(
                        saved ->
                                // A queued save leaves as refused only when nothing of it is
                                // uncertain, and names its refused commands; one stopped on its
                                // call names none, and its items are those that stand.
                                saved.refused().isEmpty()
                                        ? Stopped.onCall(
                                                saved.why().failure(),
                                                saved.items(),
                                                !saved.items().isEmpty())
                                        : new Stopped(
                                                saved.why().failure(),
                                                saved.items(),
                                                saved.why().thrown(),
                                                true));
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
        return outbox.saved(group).filter(saved -> !saved.stopped());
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
    public CommandOutcome resendUntold(
            final String group,
            final java.time.Instant tried,
            final UnknownOutcomes.Judgment judged) {
        return runner.resendUntold(group, tried, judged);
    }

    @Override
    public java.time.Duration untoldWait() {
        return runner.untoldWait();
    }

    @Override
    public java.util.Optional<java.util.Map<String, org.fuin.porelo.planner.store.Sought>> looks(
            final CommandOutbox.Group group, final CommandOutbox.Try tried) {
        return runner.looks(group, tried);
    }

    @Override
    public java.util.Optional<java.util.Map<String, org.fuin.porelo.planner.store.Sought>> looked(
            final CommandOutbox.Group group, final CommandOutbox.Try tried) {
        return runner.looked(group.id(), tried);
    }

    @Override
    public boolean waits(final String group) {
        return outbox.waitsUntil(group).isPresent();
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
        runner.landed(group, revision, items, tries, CommandOutbox.Note.FOUND);
    }

    @Override
    public void needless(
            final String group,
            final String revision,
            final List<String> items,
            final List<CommandOutbox.Try> tries) {
        runner.landed(group, revision, items, tries, CommandOutbox.Note.NEEDLESS);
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
