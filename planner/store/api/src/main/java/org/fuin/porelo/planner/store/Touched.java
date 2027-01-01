package org.fuin.porelo.planner.store;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Names what a save touches: every issue and story its commands write, or whose links they change.
 * A save waits for another in flight that shares a name with it. The story that merely holds an
 * issue written is not named, so two edits of two issues of one story share none. What a save's
 * rules only read is told apart, by {@link #names}.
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
     * Answers the names a save's place in the order rests on: what {@link #by} tells, the
     * repository each new item is made in, since two made side by side may take one rank, and what
     * the save's rules read beside that.
     *
     * @param commands the save's commands
     * @param board the board they are written on
     * @return the names written and the names read
     */
    public static SaveOrder.Names names(
            final Collection<? extends Command> commands, final Board board) {
        final Set<String> written = new LinkedHashSet<>(by(commands, board));
        final Set<String> read = new LinkedHashSet<>();
        final Map<String, List<String>> planned = planned(commands);
        for (final Command command : commands) {
            switch (command) {
                case Command.CreateIssue create -> written.add(made(create.issue()));
                case Command.CreateIdea create ->
                        create.idea().issues().forEach(issue -> written.add(made(issue)));
                default -> {}
            }
        }
        commands.forEach(command -> reads(command.recheck(), board, planned, read));
        read.removeAll(written);
        return new SaveOrder.Names(written, read);
    }

    /**
     * Answers the names of a save whose commands are made only once it is judged, from what its
     * request names: the items it writes, and all that a rule may read around them but the chain of
     * their blockers.
     *
     * @param written the items and other names the save may write
     * @param board the board as it stands
     * @return the names written and the names read
     */
    public static SaveOrder.Names asked(final Collection<String> written, final Board board) {
        final Set<String> items = new LinkedHashSet<>();
        written.stream().filter(name -> name.indexOf(':') < 0).forEach(items::add);
        final Set<String> read = new LinkedHashSet<>();
        reads(
                new Recheck(
                        EnumSet.of(Recheck.Need.STORY_ISSUES, Recheck.Need.PARENT),
                        items,
                        dependencies -> {}),
                board,
                Map.of(),
                read);
        written.forEach(read::remove);
        return new SaveOrder.Names(Set.copyOf(written), read);
    }

    /**
     * As {@link #names}, for commands a restart read back from disk. Their rules are gone and only
     * the versions they were judged on are left, often those of the whole board, which would hold
     * back every other save: what any rule reads around the items written is named instead.
     *
     * @param commands the commands read back
     * @param board the board they are written on
     * @return the names written and the names read
     */
    public static SaveOrder.Names restored(
            final Collection<? extends Command> commands, final Board board) {
        final Set<String> written = names(commands, board).written();
        final Map<String, List<String>> planned = planned(commands);
        final Set<String> items = new LinkedHashSet<>();
        written.stream().filter(name -> name.indexOf(':') < 0).forEach(items::add);
        final Set<String> read = new LinkedHashSet<>();
        reads(
                new Recheck(EnumSet.allOf(Recheck.Need.class), items, dependencies -> {}),
                board,
                planned,
                read);
        read.removeAll(written);
        return new SaveOrder.Names(written, read);
    }

    private static Map<String, List<String>> planned(final Collection<? extends Command> commands) {
        final Map<String, List<String>> planned = new HashMap<>();
        for (final Command command : commands) {
            if (command instanceof Command.SetBlockers set) {
                planned.put(set.issue(), set.blockedBy());
            }
        }
        return planned;
    }

    /** The name of the items made in a repository; no issue's id holds a colon. */
    private static String made(final NewIssue issue) {
        return made(issue.repository());
    }

    /**
     * Answers the name of the items made in a repository, which equals no issue's id.
     *
     * @param repository the repository's name
     * @return the name
     */
    public static String made(final String repository) {
        return "made:" + repository;
    }

    /** What a rule reads afresh, by the same links the store walks for it. */
    private static void reads(
            final Recheck recheck,
            final Board board,
            final Map<String, List<String>> planned,
            final Set<String> read) {
        if (recheck.needs().isEmpty() || recheck.needs().equals(Set.of(Recheck.Need.LABELS))) {
            // A repository's labels are no item; the command that writes them names them.
            return;
        }
        final BoardIndex index = BoardIndex.of(board);
        read.addAll(recheck.from());
        for (final String id : recheck.from()) {
            if (recheck.needs().contains(Recheck.Need.STORY_ISSUES)) {
                held(id, index, read);
            }
            if (recheck.needs().contains(Recheck.Need.PARENT)) {
                board.issue(id).map(Issue::parent).ifPresent(read::add);
                index.stories(id)
                        .forEach(
                                story -> {
                                    read.add(story.id());
                                    held(story.id(), index, read);
                                });
            }
        }
        if (recheck.needs().contains(Recheck.Need.BLOCKERS)) {
            final Deque<String> chain = new ArrayDeque<>(recheck.from());
            final Set<String> followed = new HashSet<>();
            while (!chain.isEmpty()) {
                final String id = chain.poll();
                if (followed.add(id)) {
                    read.add(id);
                    board.issue(id).map(Issue::blockedBy).ifPresent(chain::addAll);
                    chain.addAll(planned.getOrDefault(id, List.of()));
                }
            }
        }
    }

    /** The issues a story lists and those that name an item as their parent. */
    private static void held(final String id, final BoardIndex index, final Set<String> read) {
        index.storiesById(id).forEach(story -> read.addAll(story.issues()));
        index.children(id).forEach(child -> read.add(child.id()));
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
            case Command.Write write -> {
                names.add(write.target());
                if (write.writes().issues().containsKey(write.target())) {
                    followed(write.target(), board, names);
                }
            }
            case Command.SetFields set -> names.add(set.issue());
            case Command.SetText set -> names.add(set.item());
            case Command.Comment comment -> names.add(comment.issue());
            case Command.SaveResult save -> {
                names.add(save.issue());
                followed(save.issue(), board, names);
            }
            case Command.AddFigures add -> names.add(add.issue());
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

    /** A move of an issue moves each story that holds it. */
    private static void followed(final String issue, final Board board, final Set<String> names) {
        BoardIndex.of(board).stories(issue).forEach(story -> names.add(story.id()));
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
