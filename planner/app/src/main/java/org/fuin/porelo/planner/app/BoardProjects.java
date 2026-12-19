package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.function.Consumer;
import org.fuin.porelo.planner.app.answers.ChangedItem;
import org.fuin.porelo.planner.core.ItemSaves;
import org.fuin.porelo.planner.core.WorkBeside;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;

/** The projects the planner was given, as the tracker sees them: their boards, not their runs. */
public interface BoardProjects extends ChangedItems {

    /**
     * One given project, its parts read together, so a call that reads them never mixes a project
     * given anew with the one before.
     */
    interface Given {

        /** Its own repository's clone URL. */
        String repository();

        /** Its branch, or null for the remote's default. */
        @Nullable String branch();

        /** Its store. */
        PlanningStore store();

        /** The ways its board is written beside its runs. */
        ItemSaves saves();

        /** The work its board is told with. */
        WorkBeside beside();
    }

    /**
     * Answers a known project's store.
     *
     * @param project the project's name
     * @return its store
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     */
    PlanningStore store(String project);

    /**
     * Answers a known project's source and store from one entry.
     *
     * @param project the project's name
     * @return the project as given
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     */
    Given given(String project);

    /**
     * Opens a known project's store anew from the same source, after a change the store reads only
     * when it is opened.
     *
     * @param project the project's name, already checked
     * @param change the change, made before the old store is retired
     * @throws Refusal {@code NoSuchProject} when the planner does not plan it
     */
    void reopen(String project, Runnable change);

    /**
     * Tells a listener each project whose store is retired, given anew or forgotten.
     *
     * @param listener takes the project's name
     */
    void onRetired(Consumer<String> listener);

    /**
     * Tells a listener each project a save was made in that no window's call answers, such as a
     * group its queue ran again after the planner started.
     *
     * @param listener takes the project's name
     */
    void onSaved(Consumer<String> listener);

    /**
     * Tells a listener each project whose store's board changed outside every call to it; told on
     * the store's own thread.
     *
     * @param listener takes the project's name
     */
    void onChanged(Consumer<String> listener);

    /**
     * Answers the saves a project's outbox keeps for the owner account: for a project whose saves
     * go through no outbox only how its newest saves ended, and none for one not given.
     *
     * @param project the project's name
     * @return its held saves
     */
    HeldSaves held(String project);

    /**
     * Tells what stands beside a project's board that saves of it ended.
     *
     * @param project the project's name
     */
    void savesEnded(String project);

    /**
     * Has a project's plan notes take the board a save of the planner left.
     *
     * @param project the project's name
     */
    void planNotesSaved(String project);

    /**
     * Has a project's plan notes take the board a read of the tracker found.
     *
     * @param project the project's name
     * @param board the board read
     */
    void planNotesRead(String project, Board board);

    @Override
    default List<ChangedItem> changed(final String project, final List<String> ids) {
        return BoardController.changed(store(BoardController.name(project)), ids);
    }
}
