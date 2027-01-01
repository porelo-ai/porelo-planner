package org.fuin.porelo.planner.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.Worker;
import org.jspecify.annotations.Nullable;

/**
 * Checks a new issue a person wrote against the board a window shows, before the store writes a
 * file from it; a refusal names the field and never repeats what was sent.
 */
public final class NewIssues {

    /** Why an issue of the project's own repository is held where the project names others. */
    static final String OWN_REPOSITORY =
            "No task works in the project's own repository, since the project names other"
                    + " repositories.";

    /** The refusal's name the window reads. */
    public static final String REFUSED = "IssueNotAllowed";

    /** The sizes an issue may be given. */
    public static final List<String> SIZES = List.of("XS", "S", "M", "L", "XL");

    /** Anything that would break a title's one line: a control character or a line separator. */
    private static final Pattern BREAKS = Pattern.compile("[\\p{Cntrl}\\u0085\\u2028\\u2029]");

    private NewIssues() {}

    /**
     * Checks the fields and answers the issue the store writes.
     *
     * @param board the board the window shows
     * @param repository the repository's name
     * @param title the title
     * @param mustBeTrue what must be true
     * @param size the size, or null
     * @param worker who works it, {@code AGENT} or {@code MANUAL}; null for {@code AGENT}
     * @return the issue, its title without the spaces around it
     * @throws Moves.Refused {@code IssueNotAllowed} naming the first field out of bounds
     */
    public static NewIssue check(
            final Board board,
            final @Nullable String repository,
            final @Nullable String title,
            final @Nullable String mustBeTrue,
            final @Nullable String size,
            final @Nullable String worker) {
        return check(board, repository, title, mustBeTrue, size, worker, null);
    }

    /**
     * Checks the fields, the proposer's name too, and answers the issue the store writes.
     *
     * @param board the board the window shows
     * @param repository the repository's name
     * @param title the title
     * @param mustBeTrue what must be true
     * @param size the size, or null
     * @param worker who works it, {@code AGENT} or {@code MANUAL}; null for {@code AGENT}
     * @param proposedBy the name of the caller that proposed it, as it was sent, or null when none
     *     did
     * @return the issue, its title without the spaces around it
     * @throws Moves.Refused {@code IssueNotAllowed} naming the first field out of bounds
     */
    public static NewIssue check(
            final Board board,
            final @Nullable String repository,
            final @Nullable String title,
            final @Nullable String mustBeTrue,
            final @Nullable String size,
            final @Nullable String worker,
            final @Nullable String proposedBy) {
        if (repository == null || !board.names().contains(repository)) {
            throw refused("repository", "The repository is no repository of the project.");
        }
        if (title == null || BREAKS.matcher(title).find()) {
            throw refused("title", "The title must be one line without control characters.");
        }
        final String line = title.strip();
        final Takes.Most longest = board.takes().mostTitle();
        if (line.isEmpty() || !longest.holds(line)) {
            throw refused(
                    "title",
                    "The title must have 1 to "
                            + longest.most()
                            + " characters"
                            + longest.by()
                            + ".");
        }
        final Takes.Most text = board.takes().mostText();
        if (mustBeTrue == null || mustBeTrue.isBlank() || !text.holds(mustBeTrue)) {
            throw refused(
                    "mustBeTrue",
                    "What must be true must have 1 to "
                            + text.most()
                            + " characters"
                            + text.by()
                            + ".");
        }
        if (size != null && !SIZES.contains(size)) {
            throw refused("size", "The size must be one of " + String.join(", ", SIZES) + ".");
        }
        // Taken as sent, never stripped: the name is written into the file as it stands.
        if (proposedBy != null && !Ids.isTask(proposedBy)) {
            throw refused("proposedBy", "The member proposedBy must be a caller's name.");
        }
        return new NewIssue(repository, line, mustBeTrue, size, worker(worker), proposedBy);
    }

    /**
     * Refuses a new issue for a task in a repository where no task starts, by the rule of the start
     * itself.
     *
     * @param board the board the window shows
     * @param repository the repository's name
     * @throws Moves.Refused {@code IssueNotAllowed} naming the repositories it may lie in
     */
    public static void startable(final Board board, final String repository) {
        if (noTaskWorksIn(board, repository)) {
            throw refused(
                    "repository",
                    OWN_REPOSITORY
                            + " The issue can lie in one of these: "
                            + String.join(
                                    ", ",
                                    board.names().stream()
                                            .filter(name -> !noTaskWorksIn(board, name))
                                            .toList())
                            + ".");
        }
    }

    /** Whether a repository is the project's own beside others, where no task starts. */
    static boolean noTaskWorksIn(final Board board, final String repository) {
        return board.repositories().size() > 1
                && repository.equals(board.repositories().getFirst().name());
    }

    private static Worker worker(final @Nullable String worker) {
        if (worker == null) {
            return Worker.AGENT;
        }
        for (final Worker known : Worker.values()) {
            if (known.name().equals(worker)) {
                return known;
            }
        }
        throw refused("worker", "The worker must be AGENT or MANUAL.");
    }

    /**
     * A refusal of a new issue, as the window reads it.
     *
     * @param field the field it names, or empty when it is about none
     * @param reason the words the window shows
     * @return the refusal
     */
    public static Moves.Refused refused(final String field, final String reason) {
        final Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("field", field);
        parameters.put("reason", reason);
        return new Moves.Refused(REFUSED, reason, parameters);
    }

    /**
     * Refuses a new issue in a story that holds as many as the tracker takes, before it is made:
     * made first, it would stand outside the story.
     *
     * @param board the board the window shows
     * @param story the story it is to join
     * @throws Moves.Refused {@code IssueNotAllowed} when the story is full
     */
    public static void joins(final Board board, final String story) {
        final Takes.Most most = board.takes().mostChildren();
        if (board.story(story).map(held -> held.issues().size() >= most.most()).orElse(false)) {
            throw refused("story", Edits.tooManyIssues(most));
        }
    }

    /**
     * The refusal of a state a new issue cannot start in, because the workflow does not name it.
     *
     * @param board the board whose workflow it is
     * @return the refusal
     */
    public static Moves.Refused notAnInitialState(final Board board) {
        final String reason = "A new issue must start in an open state of the workflow.";
        return new Moves.Refused(
                "StateNotAllowed",
                reason,
                Moves.item("", board.workflow().states().get(0), "", reason));
    }
}
