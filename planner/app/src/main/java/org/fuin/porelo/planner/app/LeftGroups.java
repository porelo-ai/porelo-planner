package org.fuin.porelo.planner.app;

import java.util.List;

/**
 * The groups a stop of the planner left waiting whose maker settles them. None has a place in the
 * order of the saves and none is sent until its maker releases it, so a save of anybody else goes
 * ahead; one nobody releases stays in the file and holds nothing up.
 */
interface LeftGroups {

    /** None, as of a project whose saves go through no outbox. */
    LeftGroups NONE =
            new LeftGroups() {
                @Override
                public List<CommandOutbox.Group> left() {
                    return List.of();
                }

                @Override
                public void release(final String group) {}

                @Override
                public void hold(final String group, final Throwable why) {}
            };

    /**
     * The groups a stop left whose maker settles them, in the file's order, one held in part among
     * them.
     *
     * @return the groups, each with all of its commands
     */
    List<CommandOutbox.Group> left();

    /**
     * Gives a group held back its place among the saves now and has it sent in its turn, judged on
     * its own versions; nothing for any other group.
     *
     * @param group the group's id
     */
    void release(String group);

    /**
     * Holds a group for the owner account: each command of it waiting or begun is held; those done
     * stay done, and one held already stays as it is.
     *
     * @param group the group's id
     * @param why why it is held
     */
    void hold(String group, Throwable why);
}
