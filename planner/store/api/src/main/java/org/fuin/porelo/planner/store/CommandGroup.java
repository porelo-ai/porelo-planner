package org.fuin.porelo.planner.store;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The commands one save makes, in the order they are written: issues first, a story's close after
 * them. A command refused stops the commands after it that cannot stand without it, and no other.
 *
 * @param id the group's own id
 * @param commands the commands, at least one, each with an id of its own
 * @param settles whether whoever made the group settles it: it keeps how the group ended in a
 *     record of its own and repairs what was left, as a story's run does; false for a window's save
 * @param caller the task whose call made the group, {@code task:<project>:<task>}, empty for the
 *     window's: the store names it on what the group changed
 * @param window the window whose save queued the group, empty for an agent's or a run's: a later
 *     save of the same window is judged behind it on the items it writes
 * @param needs by a command's id the commands before it that it cannot stand without; a command not
 *     named here cannot stand without any one before it
 * @param rules for a save the planner makes itself, by the id of each issue it moves on, the
 *     working state whose work rule it follows; such a move is the planner's, whoever's call the
 *     group is made in. Empty for any other save
 */
public record CommandGroup(
        String id,
        List<Command> commands,
        boolean settles,
        String caller,
        String window,
        Map<String, List<String>> needs,
        Map<String, String> rules) {

    /** The most characters a window's id holds. */
    public static final int MOST_WINDOW = 64;

    /** A window's id: letters, digits, dots, dashes and underscores. */
    private static final Pattern WINDOW = Pattern.compile("[A-Za-z0-9._-]{1," + MOST_WINDOW + "}");

    /**
     * A window's save.
     *
     * @param id the group's own id
     * @param commands the commands
     */
    public CommandGroup(final String id, final List<Command> commands) {
        this(id, commands, false);
    }

    /**
     * A save of the window or of one who settles it, made by no task.
     *
     * @param id the group's own id
     * @param commands the commands
     * @param settles whether whoever made the group settles it: it keeps how the group ended in a
     *     record of its own and repairs what was left, as a story's run does; false for a window's
     *     save
     */
    public CommandGroup(final String id, final List<Command> commands, final boolean settles) {
        this(id, commands, settles, "");
    }

    /**
     * A save made by the caller given, queued by no window.
     *
     * @param id the group's own id
     * @param commands the commands
     * @param settles whether whoever made the group settles it: it keeps how the group ended in a
     *     record of its own and repairs what was left, as a story's run does; false for a window's
     *     save
     * @param caller the task whose call made the group, empty for the window's
     */
    public CommandGroup(
            final String id,
            final List<Command> commands,
            final boolean settles,
            final String caller) {
        this(id, commands, settles, caller, "");
    }

    /**
     * A save made by the caller and queued by the window given, each command of which cannot stand
     * without every one before it.
     *
     * @param id the group's own id
     * @param commands the commands
     * @param settles whether whoever made the group settles it: it keeps how the group ended in a
     *     record of its own and repairs what was left, as a story's run does; false for a window's
     *     save
     * @param caller the task whose call made the group, empty for the window's
     * @param window the window whose save queued the group, empty for none
     */
    public CommandGroup(
            final String id,
            final List<Command> commands,
            final boolean settles,
            final String caller,
            final String window) {
        this(id, commands, settles, caller, window, Map.of(), Map.of());
    }

    /**
     * Refuses a blank id, an empty group, a command id named twice, a caller that is no task's
     * name, a window's id malformed and a command that needs none before it.
     */
    public CommandGroup {
        if (!window.isEmpty()) {
            window(window);
        }
        if (!caller.isEmpty()) {
            TaskName.checked(caller);
        }
        if (id.isBlank()) {
            throw new IllegalArgumentException("A command group is named by an id.");
        }
        commands = List.copyOf(commands);
        if (commands.isEmpty()) {
            throw new IllegalArgumentException("A command group holds a command.");
        }
        final var ids = new HashSet<String>();
        final var copied = new HashMap<String, List<String>>();
        needs.forEach((command, before) -> copied.put(command, List.copyOf(before)));
        needs = Map.copyOf(copied);
        rules = Map.copyOf(rules);
        for (final Command command : commands) {
            if (!ids.containsAll(needs.getOrDefault(command.id(), List.of()))) {
                throw new IllegalArgumentException("A command needs one that is not before it.");
            }
            if (!ids.add(command.id())) {
                throw new IllegalArgumentException("A command id is named twice in a group.");
            }
        }
    }

    /**
     * Checks a window's id before it is written anywhere.
     *
     * @param id the id
     * @return the id
     * @throws IllegalArgumentException for an id that is no window's, which is never shown
     */
    public static String window(final String id) {
        if (!WINDOW.matcher(id).matches()) {
            throw new IllegalArgumentException("A window's id is short and plain.");
        }
        return id;
    }

    /**
     * Answers the same group queued by the window given.
     *
     * @param named the window's id, or empty for none
     * @return the group with that window
     */
    public CommandGroup from(final String named) {
        return new CommandGroup(id, commands, settles, caller, named, needs, rules);
    }

    /**
     * Answers the same group with what each command cannot stand without.
     *
     * @param named by a command's id the ids of the commands before it
     * @return the group with those needs
     */
    public CommandGroup needing(final Map<String, List<String>> named) {
        return new CommandGroup(id, commands, settles, caller, window, named, rules);
    }

    /**
     * Answers the same group made by the caller given.
     *
     * @param named the task's name, {@code task:<project>:<task>}, or empty for the window
     * @return the group with that caller
     */
    public CommandGroup by(final String named) {
        return new CommandGroup(id, commands, settles, named, window, needs, rules);
    }

    /**
     * Answers the same group as one the planner makes itself by its work rules.
     *
     * @param named by the id of each issue it moves on the working state whose rule it follows
     * @return the group with those rules
     */
    public CommandGroup under(final Map<String, String> named) {
        return new CommandGroup(id, commands, settles, caller, window, needs, named);
    }
}
