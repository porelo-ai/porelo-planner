package org.fuin.porelo.planner.app;

/** How many commands the outboxes of the open projects hold back. */
final class HeldCommands {

    private HeldCommands() {}

    /**
     * Counts them.
     *
     * @param projects the projects
     * @return their number
     */
    static long of(final TrackerProjects projects) {
        return projects.names().stream()
                .flatMap(project -> projects.held(project).groups().stream())
                .flatMap(group -> group.commands().stream())
                .filter(command -> command.state() == CommandOutbox.State.HELD)
                .count();
    }
}
