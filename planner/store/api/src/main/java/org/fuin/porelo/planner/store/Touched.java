package org.fuin.porelo.planner.store;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Names what a save touches: every issue and story its commands write, or whose links they change.
 * A save waits for another in flight that shares a name with it. The story that merely holds an
 * issue written is not named, so two edits of two issues of one story share none. What a save's
 * rules only read is not named either.
 */
public final class Touched {

    /** Opens the name of a repository's labels; no issue's id holds a colon. */
    private static final String LABELS = "labels:";

    private Touched() {}

    /**
     * Answers the names a save touches on the board as it stands. The board tells which issues a
     * list gains or loses and which story each comes from, so the set is named anew whenever the
     * board may have moved. A new item has no name yet and is left out: nobody else knows it. A
     * create sent again may also write what its earlier try left, which no name here tells.
     *
     * @param commands the save's commands
     * @param board the board they are written on
     * @return the names, each once, in the order first met
     */
    public static Set<String> by(final Collection<? extends Command> commands, final Board board) {
        final Set<String> names = new LinkedHashSet<>();
        commands.forEach(command -> add(command, board, names));
        return names;
    }

    /**
     * Answers the name of a repository's labels, which equals no issue's id.
     *
     * @param repository the repository's name
     * @return the name
     */
    public static String labels(final String repository) {
        return LABELS + repository;
    }

    // No default: a new kind of command does not compile without its answer.
    private static void add(final Command command, final Board board, final Set<String> names) {
        switch (command) {
            case Command.Write write -> names.add(write.target());
            case Command.SetFields set -> names.add(set.issue());
            case Command.SetText set -> names.add(set.item());
            case Command.Comment comment -> names.add(comment.issue());
            case Command.SetBlockers set -> {
                names.add(set.issue());
                final List<String> before =
                        board.issue(set.issue()).map(Issue::blockedBy).orElse(List.of());
                names.addAll(changed(before, set.blockedBy()));
            }
            case Command.SetStoryIssues set -> {
                names.add(set.story());
                final List<String> before =
                        board.story(set.story()).map(Story::issues).orElse(List.of());
                changed(before, set.issues()).forEach(issue -> hung(issue, board, names));
            }
            case Command.CorrectLabels labels -> names.add(labels(labels.repository()));
            case Command.CreateIssue create -> under(create.issue(), names);
            case Command.CreateIdea create ->
                    create.idea().issues().forEach(issue -> under(issue, names));
            case Command.CreateStory create ->
                    create.story().existing().forEach(issue -> hung(issue, board, names));
            case Command.AddUnlisted add -> names.add(add.issue());
        }
    }

    /** A new issue changes the story it goes under. */
    private static void under(final NewIssue issue, final Set<String> names) {
        final String story = issue.story();
        if (story != null) {
            names.add(story);
        }
    }

    /** An issue hung in or taken out, with every item that holds it now: each loses it. */
    private static void hung(final String issue, final Board board, final Set<String> names) {
        names.add(issue);
        board.issue(issue).map(Issue::parent).ifPresent(names::add);
        BoardIndex.of(board).stories(issue).forEach(story -> names.add(story.id()));
    }

    /** The ids that stand in one of two lists alone. */
    private static List<String> changed(final List<String> before, final List<String> after) {
        final List<String> changed = new ArrayList<>();
        before.stream().filter(id -> !after.contains(id)).forEach(changed::add);
        after.stream().filter(id -> !before.contains(id)).forEach(changed::add);
        return changed;
    }
}
