package org.fuin.porelo.planner.store;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Puts a command of a group on the versions a write of the same group left. A command judged with
 * the group on the items as they stood before it names an item an earlier command of the group
 * wrote; that item's version has moved by the group's own hand, so the command is held to the
 * version that write answered, and a change by anyone else since is still refused. This holds for
 * every item the command is judged on, not only the one it writes: a story's issue list is judged
 * on each issue it gains too, which a write of that issue's fields moves.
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
            case Command.SaveResult save -> save.issue();
            case Command.CorrectLabels labels -> labels.repository();
            case Command.Comment comment -> comment.issue();
            case Command.AddFigures add -> add.issue();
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
     * Answers the command judged on the versions earlier commands of its group left of the items
     * its basis names. Only a version a write answered counts: an item no earlier write answered
     * keeps the version the command was judged on, so a change by another writer since is refused
     * as changed and never written over.
     *
     * @param command the command
     * @param left the versions the earlier writes of the group answered, by item id
     * @return the command with each version its basis names taken from them where they hold one, or
     *     itself when that changes none
     */
    public static Command of(final Command command, final Map<String, Version> left) {
        final Map<String, Version> items = new LinkedHashMap<>(command.basis().items());
        boolean moved = false;
        for (final Map.Entry<String, Version> item : items.entrySet()) {
            final @Nullable Version now = left.get(item.getKey());
            if (now != null && !now.equals(item.getValue())) {
                item.setValue(now);
                moved = true;
            }
        }
        if (!moved) {
            return command;
        }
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
            case Command.SaveResult save ->
                    new Command.SaveResult(
                            save.id(),
                            save.issue(),
                            save.result(),
                            save.stage(),
                            rebased,
                            save.recheck(),
                            save.stood());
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
