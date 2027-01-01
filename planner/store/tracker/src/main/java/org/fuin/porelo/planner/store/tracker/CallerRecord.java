package org.fuin.porelo.planner.store.tracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Fields;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.issues.AttachmentLinks;
import org.jspecify.annotations.Nullable;

/**
 * The comment that names a task on an item one of its saves changed: the marker on its first line,
 * then one short line with the task's name and what the save changed on that item, so the person
 * reads in the tracker which task made a change the person did not make.
 */
final class CallerRecord {

    /** The first line of every such comment, by which a reader tells it from a person's. */
    static final String MARKER = "<!-- porelo:caller -->";

    private CallerRecord() {}

    /**
     * Answers the comment for each item the commands changed, one per item however many commands
     * changed it, in the order the commands first name the items. A comment and a repository's
     * labels change no item and are named nowhere.
     *
     * @param caller the task's name
     * @param from the state each moved item stood in right before the commands, by its id
     * @param written the commands the save wrote
     * @param created what each create made, by the command's id
     * @return each comment's text by the item's id
     */
    static Map<String, String> texts(
            final String caller,
            final Map<String, String> from,
            final List<Command> written,
            final Map<String, CommandOutcome.Created> created) {
        final Map<String, List<String>> changes = new LinkedHashMap<>();
        // A later move of an item starts where the one before it left the item.
        final Map<String, String> standing = new LinkedHashMap<>(from);
        for (final Command command : written) {
            changes(command, standing, created.get(command.id()), changes);
        }
        final Map<String, String> texts = new LinkedHashMap<>();
        changes.forEach(
                (item, what) ->
                        texts.put(item, MARKER + "\n" + caller + " " + String.join(", ", what)));
        return texts;
    }

    private static void changes(
            final Command command,
            final Map<String, String> from,
            final CommandOutcome.@Nullable Created made,
            final Map<String, List<String>> changes) {
        switch (command) {
            case Command.Write write -> written(write.writes(), from, changes);
            case Command.SetFields set ->
                    add(changes, set.issue(), "set its " + fields(set.fields()));
            case Command.SetText set -> add(changes, set.item(), text(set.edit().attachment()));
            case Command.SetBlockers set -> add(changes, set.issue(), "set what blocks it");
            case Command.SetStoryIssues set -> add(changes, set.story(), "set its issues");
            case Command.AddUnlisted add -> add(changes, add.issue(), "added this to the project");
            case Command.SaveResult save -> add(changes, save.issue(), "saved its stage's result");
            case Command.CreateIssue _ -> createdItems(made, changes);
            case Command.CreateIdea _ -> createdItems(made, changes);
            case Command.CreateStory _ -> {
                if (made != null) {
                    add(changes, made.item(), "created this");
                }
            }
            case Command.Comment _ -> {
                // The task's comment opens with its name already.
            }
            case Command.AddFigures _ -> {
                // The figures are kept in a comment that names their task.
            }
            case Command.CorrectLabels _ -> {
                // A repository's labels belong to no item.
            }
        }
    }

    private static String text(final @Nullable AttachmentEdit attachment) {
        return switch (attachment) {
            case null -> "edited its text";
            // The comment is Markdown too, so a file's name opens nothing in it either.
            case AttachmentEdit.Add add ->
                    "attached " + AttachmentLinks.escaped(AttachmentLinks.name(add));
            case AttachmentEdit.Remove remove ->
                    "removed the attachment "
                            + AttachmentLinks.escaped(AttachmentLinks.name(remove));
        };
    }

    /** Names the items a create made, the item and the issues made with it. */
    private static void createdItems(
            final CommandOutcome.@Nullable Created made, final Map<String, List<String>> changes) {
        if (made == null) {
            return;
        }
        add(changes, made.item(), "created this");
        made.issues().forEach(issue -> add(changes, issue, "created this"));
    }

    private static void written(
            final Writes writes,
            final Map<String, String> from,
            final Map<String, List<String>> changes) {
        writes.issues()
                .forEach(
                        (id, to) -> {
                            moved(changes, id, from.get(id), to);
                            from.put(id, to);
                        });
        writes.stories()
                .forEach(
                        (id, to) -> {
                            moved(changes, id, from.get(id), to);
                            from.put(id, to);
                        });
        writes.workers()
                .forEach(
                        (id, worker) ->
                                add(
                                        changes,
                                        id,
                                        "set its worker to "
                                                + worker.name().toLowerCase(Locale.ROOT)));
        writes.priorities()
                .forEach((id, priority) -> add(changes, id, "set its priority to " + priority));
        writes.plans()
                .forEach(
                        (id, plan) ->
                                add(
                                        changes,
                                        id,
                                        plan.isEmpty()
                                                ? "cleared its plan"
                                                : "set its plan to " + plan));
    }

    /** Names a move; one into the state the item stood in changed nothing and is not named. */
    private static void moved(
            final Map<String, List<String>> changes,
            final String id,
            final @Nullable String from,
            final String to) {
        if (to.equals(from)) {
            return;
        }
        add(
                changes,
                id,
                from == null ? "moved this to " + to : "moved this from " + from + " to " + to);
    }

    private static String fields(final Fields fields) {
        final List<String> names = new ArrayList<>();
        fields.named().stream()
                .sorted()
                .forEach(field -> names.add(field.name().toLowerCase(Locale.ROOT)));
        return names.isEmpty() ? "fields" : String.join(" and ", names);
    }

    private static void add(
            final Map<String, List<String>> changes, final String item, final String what) {
        changes.computeIfAbsent(item, any -> new ArrayList<>()).add(what);
    }
}
