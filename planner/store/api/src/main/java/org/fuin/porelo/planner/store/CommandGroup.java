package org.fuin.porelo.planner.store;

import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The commands one save makes, in the order they are written: issues first, a story's close after
 * them. A command refused stops the commands after it.
 *
 * @param id the group's own id
 * @param commands the commands, at least one, each with an id of its own
 * @param story the story whose run saves the group, empty for a window's save
 * @param caller the task whose call made the group, {@code task:<project>:<task>}, empty for the
 *     window's: the store names it on what the group changed
 */
public record CommandGroup(String id, List<Command> commands, String story, String caller) {

    /** A task's name as its certificate's principal gives it: two names after {@code task:}. */
    private static final Pattern TASK =
            Pattern.compile("task:[A-Za-z0-9._-]{1,100}:[A-Za-z0-9._-]{1,100}");

    /**
     * A window's save.
     *
     * @param id the group's own id
     * @param commands the commands
     */
    public CommandGroup(final String id, final List<Command> commands) {
        this(id, commands, "");
    }

    /**
     * A save of the window or of a story's run, made by no task.
     *
     * @param id the group's own id
     * @param commands the commands
     * @param story the story whose run saves the group, empty for a window's save
     */
    public CommandGroup(final String id, final List<Command> commands, final String story) {
        this(id, commands, story, "");
    }

    /**
     * Refuses a blank id, an empty group, a command id named twice, a story id malformed and a
     * caller that is no task's name.
     */
    public CommandGroup {
        if (!story.isEmpty()) {
            Ids.story(story);
        }
        if (!caller.isEmpty()) {
            task(caller);
        }
        if (id.isBlank()) {
            throw new IllegalArgumentException("A command group is named by an id.");
        }
        commands = List.copyOf(commands);
        if (commands.isEmpty()) {
            throw new IllegalArgumentException("A command group holds a command.");
        }
        final var ids = new HashSet<String>();
        for (final Command command : commands) {
            if (!ids.add(command.id())) {
                throw new IllegalArgumentException("A command id is named twice in a group.");
            }
        }
    }

    /**
     * Checks a task's name, {@code task:<project>:<task>}, before it is written anywhere.
     *
     * @param name the name
     * @return the name
     * @throws IllegalArgumentException for a name that is no task's, which is never shown
     */
    public static String task(final String name) {
        if (!TASK.matcher(name).matches()) {
            throw new IllegalArgumentException("A caller is a task's name.");
        }
        return name;
    }

    /**
     * Answers the same group made by the caller given.
     *
     * @param named the task's name, {@code task:<project>:<task>}, or empty for the window
     * @return the group with that caller
     */
    public CommandGroup by(final String named) {
        return new CommandGroup(id, commands, story, named);
    }
}
