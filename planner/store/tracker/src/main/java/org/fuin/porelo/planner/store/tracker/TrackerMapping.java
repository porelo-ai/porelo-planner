package org.fuin.porelo.planner.store.tracker;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import org.fuin.porelo.planner.store.issues.IssueMapping;
import org.fuin.porelo.planner.store.issues.ItemView;
import org.fuin.porelo.planner.store.issues.StoryStates;
import org.fuin.porelo.planner.store.issues.Waited;

/** Maps a board's items by what its configuration names. */
final class TrackerMapping {

    private TrackerMapping() {}

    /**
     * Maps the items, each known by its id. Archived items are not on the board.
     *
     * @param items every item of the project
     * @param config the project's repositories and workflow
     * @param states derives an open story's state from its issues'
     * @return the stories, the issues and the faults
     */
    static IssueMapping.Mapped read(
            final Collection<ItemView> items,
            final ProjectConfig config,
            final StoryStates states) {
        return read(items, Set.of(), config, states);
    }

    /**
     * Maps the items, each known by its id. Archived items are not on the board; an item read past
     * one page is shown warned, and a link to an item the board does not place is cut and warned,
     * or, to an archived issue the tracker has closed, a wait that is done.
     *
     * @param items every item of the project
     * @param pastPage the item ids of items read past one page of the tracker's answer, each shown
     *     warned
     * @param config the project's repositories and workflow
     * @param states derives an open story's state from its issues'
     * @return the stories, the issues and the faults
     */
    static IssueMapping.Mapped read(
            final Collection<ItemView> items,
            final Set<String> pastPage,
            final ProjectConfig config,
            final StoryStates states) {
        return read(items, pastPage, config, states, Map.of());
    }

    /**
     * Maps the items as {@link #read(Collection, Set, ProjectConfig, StoryStates)} does; an issue
     * blocked by an issue that is no item of the project waits on it, with its state as read.
     *
     * @param items every item of the project
     * @param pastPage the item ids of items read past one page of the tracker's answer, each shown
     *     warned
     * @param config the project's repositories and workflow
     * @param states derives an open story's state from its issues'
     * @param waits the blockers that are no items of the project, by their node ids, as last read
     * @return the stories, the issues and the faults
     */
    static IssueMapping.Mapped read(
            final Collection<ItemView> items,
            final Set<String> pastPage,
            final ProjectConfig config,
            final StoryStates states,
            final Map<String, Waited> waits) {
        return readPlaced(items, pastPage, config, states, waits, Map.of()).mapped();
    }

    /**
     * Maps the items as {@link #read(Collection, Set, ProjectConfig, StoryStates, Map)} does, with
     * each story's and issue's place in the board's order.
     *
     * @param items every item of the project
     * @param pastPage the item ids of items read past one page of the tracker's answer
     * @param config the project's repositories and workflow
     * @param states derives an open story's state from its issues'
     * @param waits the blockers that are no items of the project, by their node ids, as last read
     * @param parents the parents that are no items of the project, by their node ids, each with
     *     whether it is archived
     * @return the stories, the issues and the faults, with their places
     */
    static IssueMapping.Placed readPlaced(
            final Collection<ItemView> items,
            final Set<String> pastPage,
            final ProjectConfig config,
            final StoryStates states,
            final Map<String, Waited> waits,
            final Map<String, Boolean> parents) {
        return IssueMapping.readPlaced(items, pastPage, mapping(config), states, waits, parents);
    }

    /**
     * What the project's items are mapped by.
     *
     * @param config the project's repositories and workflow
     * @return the mapping
     */
    static IssueMapping.Mapping mapping(final ProjectConfig config) {
        return new IssueMapping.Mapping(
                config.workflow(),
                config.names(),
                config.forge(),
                config.owner(),
                true,
                config.priorities(),
                config.options(),
                config.takes().tracker());
    }
}
