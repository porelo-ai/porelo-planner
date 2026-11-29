package org.fuin.porelo.planner.store;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Puts a command of a group on the versions a write of the same group left. A command judged with
 * the group on the items as they stood before it names an item an earlier command of the group
 * wrote; that item's version has moved by the group's own hand, so the command is held to the
 * version that write answered, and a change by anyone else since is still refused.
 */
public final class Rebasing {

    private Rebasing() {}

    /**
     * Answers the target an item-bound command writes.
     *
     * @param command the command
     * @return the id of the item it writes, or empty for a create
     */
    public static String target(final Command command) {
        return switch (command) {
            case Command.Write write -> write.target();
            case Command.SetFields set -> set.issue();
            case Command.SetText set -> set.item();
            case Command.SetBlockers set -> set.issue();
            case Command.SetStoryIssues set -> set.story();
            case Command.CorrectLabels labels -> labels.repository();
            case Command.Comment comment -> comment.issue();
            // A new issue changes the story it goes under, so a later write of that story in the
            // group is judged on the version the create left of it; one made under no story
            // writes no item that is a target.
            case Command.CreateIssue create ->
                    create.issue().story() == null ? "" : create.issue().story();
            case Command.Create create -> "";
        };
    }

    /**
     * Answers the version an item has on a board a save answered, which is the version that save
     * left of it.
     *
     * @param board the board the save answered, or null when it answered none
     * @param id the item's id
     * @return the version, or null when the save answered no board or the board lacks the item
     */
    public static @Nullable Version left(final @Nullable Board board, final String id) {
        return board == null ? null : version(board, id);
    }

    /**
     * Answers the command judged on the version an earlier command of its group left of the item
     * the command writes. Only a version a write answered counts: when none was answered, the
     * command keeps the version it was judged on, so a change by another writer since is refused as
     * changed and never written over. Only the version of the command's own target is taken.
     *
     * @param command the command
     * @param left the versions the earlier writes of the group answered, by item id
     * @return the command with its target's version taken from them, or itself when they hold none
     *     for it or it is already on that version
     */
    public static Command of(final Command command, final Map<String, Version> left) {
        final String target = target(command);
        final @Nullable Version now = left.get(target);
        final Map<String, Version> items = new LinkedHashMap<>(command.basis().items());
        if (now == null || !items.containsKey(target) || now.equals(items.get(target))) {
            return command;
        }
        items.put(target, now);
        final Basis rebased = new Basis(items);
        return switch (command) {
            case Command.Write write ->
                    new Command.Write(
                            write.id(), write.target(), write.writes(), rebased, write.recheck());
            case Command.SetFields set ->
                    new Command.SetFields(
                            set.id(), set.issue(), set.fields(), rebased, set.recheck());
            case Command.SetText set ->
                    new Command.SetText(set.id(), set.item(), set.edit(), rebased, set.recheck());
            case Command.SetBlockers set ->
                    new Command.SetBlockers(
                            set.id(), set.issue(), set.blockedBy(), rebased, set.recheck());
            case Command.SetStoryIssues set ->
                    new Command.SetStoryIssues(
                            set.id(), set.story(), set.issues(), rebased, set.recheck());
            default -> command;
        };
    }

    private static @Nullable Version version(final Board board, final String id) {
        return board.story(id)
                .map(Story::version)
                .or(() -> board.issue(id).map(Issue::version))
                .orElse(null);
    }
}
