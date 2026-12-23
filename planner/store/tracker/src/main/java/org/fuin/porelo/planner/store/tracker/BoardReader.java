package org.fuin.porelo.planner.store.tracker;

import org.fuin.porelo.planner.store.issues.Waited;
import org.jspecify.annotations.Nullable;

/** Reads the whole the tracker project and maps it to a board. */
@FunctionalInterface
public interface BoardReader {

    /**
     * Reads every item of the project, archived ones included, and maps them.
     *
     * @param config what to read and with which ids
     * @return the snapshot, its faults naming each item left out
     * @throws org.fuin.porelo.planner.store.StoreException if the tracker cannot be read
     */
    Snapshot read(ProjectConfig config);

    /**
     * Reads the project as {@link #read(ProjectConfig)} does; a read that holds no lock a save
     * waits for may also wait out a short rate limit the tracker names, so it is not cut off by it.
     *
     * @param config what to read with
     * @param rateWaits whether the read may wait for the tracker's rate limit
     * @return the snapshot
     */
    default Snapshot read(final ProjectConfig config, final boolean rateWaits) {
        return read(config);
    }

    /**
     * Reads the project as {@link #read(ProjectConfig, boolean)} does, for a reload a person asks
     * for: a tracker that answers from a cache of its own throws it away and reads anew.
     *
     * @param config what to read with
     * @return the snapshot
     */
    default Snapshot reload(final ProjectConfig config) {
        return read(config, true);
    }

    /**
     * Answers how far a whole read under way has come.
     *
     * @return the progress, or empty while none runs
     */
    default java.util.Optional<org.fuin.porelo.planner.store.ReadProgress> progress() {
        return java.util.Optional.empty();
    }

    /**
     * Reads again only the issues a save touched and maps the board anew from the snapshot held; a
     * reader that cannot reads the whole project.
     *
     * @param config what to read with, as the project's files name it now
     * @param held the snapshot the save was made against
     * @param touched what the save touched
     * @return the snapshot
     */
    default Snapshot reread(
            final ProjectConfig config, final Snapshot held, final Touched.Ids touched) {
        return read(config);
    }

    /**
     * Reads again only the issues a look named and maps the board anew, each item read archived as
     * the look's list showed it: a read of an issue by id does not tell whether its item is.
     *
     * @param config what to read with, as the project's files name it now
     * @param held the snapshot the look's answer is folded into
     * @param touched what to read again
     * @param archived whether each item the look's list showed is archived, by the items' ids
     * @return the snapshot
     */
    default Snapshot reread(
            final ProjectConfig config,
            final Snapshot held,
            final Touched.Ids touched,
            final java.util.Map<String, Boolean> archived) {
        return reread(config, held, touched);
    }

    /**
     * Reads from the tracker what {@link #reread(ProjectConfig, Snapshot, Touched.Ids,
     * java.util.Map)} would, without laying it onto a board, so it can be laid onto the newest
     * board held.
     *
     * @param config what to read with, as the project's files name it now
     * @param held the snapshot the read is made against
     * @param touched what to read again
     * @param archived whether each item a look's list showed is archived, by the items' ids
     * @return what was read; a reader that cannot read by id answers the board read again whole
     */
    default Reread fetch(
            final ProjectConfig config,
            final Snapshot held,
            final Touched.Ids touched,
            final java.util.Map<String, Boolean> archived) {
        return Reread.whole(reread(config, held, touched, archived));
    }

    /**
     * Lays what a fetch read onto a board, without asking the tracker.
     *
     * @param newest the board to lay it onto, the newest held
     * @param delta what was read
     * @return the board with it
     */
    default Snapshot apply(final Snapshot newest, final Reread delta) {
        return java.util.Objects.requireNonNull(
                delta.whole(), "a reader that fetches by id applies");
    }

    /**
     * Reads again from the tracker the state of the issues the board's issues wait on that are no
     * items of it, without laying it onto a board.
     *
     * @param config what to read with, as the project's files name it now
     * @param held the snapshot whose waits are read again
     * @return the waits read, laid on by {@link #apply(Snapshot, Reread)}; null when none changed
     */
    default @Nullable Reread fetchWaits(final ProjectConfig config, final Snapshot held) {
        final Snapshot fresh = rewait(config, held);
        return fresh == held ? null : Reread.whole(fresh);
    }

    /**
     * Reads again the state of the issues the board's issues wait on that are no items of it, and
     * maps the board anew from the snapshot held; a reader that cannot reads the whole project.
     *
     * @param config what to read with, as the project's files name it now
     * @param held the snapshot whose waits are read again
     * @return the snapshot, the one held when no wait changed
     */
    default Snapshot rewait(final ProjectConfig config, final Snapshot held) {
        return read(config);
    }

    /**
     * What a start reads now of the issues it offers: their own blockers, and the state of those
     * that are no items of the board.
     *
     * @param blockers each issue's blockers as the tracker names them now, by the issue's node id;
     *     an issue not read now is absent
     * @param unread the node ids of the issues asked for whose blockers could not be read whole
     * @param waits the state of the blockers that are no items of the board, by their node ids; one
     *     whose state was not read is not known done
     */
    record StartRead(
            java.util.Map<String, java.util.List<BoardModel.IssueRef>> blockers,
            java.util.Set<String> unread,
            java.util.Map<String, Waited> waits) {

        /** Copies the collections. */
        public StartRead {
            blockers = java.util.Map.copyOf(blockers);
            unread = java.util.Set.copyOf(unread);
            waits = java.util.Map.copyOf(waits);
        }
    }

    /**
     * Reads now, in one small call for up to a hundred issues, the blockers of the issues named and
     * the state of those that are no items of the board, as a start reads them before it offers
     * work on them: a blocker added or reopened since the board was read is seen.
     *
     * @param config what to read with, as the project's files name it now
     * @param held the snapshot that names the waits
     * @param issueIds the node ids of the issues whose blockers are read
     * @return what was read; a reader that cannot read them answers the snapshot's waits alone
     */
    default StartRead waitsOf(
            final ProjectConfig config, final Snapshot held, final java.util.Set<String> issueIds) {
        return new StartRead(java.util.Map.of(), java.util.Set.of(), held.waits());
    }

    /**
     * Answers the time now, as the reader's clock tells it, which a board read is timed by.
     *
     * @return the time
     */
    default java.time.Instant now() {
        return java.time.Instant.now();
    }
}
