package org.fuin.porelo.planner.core.porelo;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ItemNames;
import org.fuin.porelo.planner.store.Story;
import org.jspecify.annotations.Nullable;

/**
 * The name a person is shown for a task the planner starts: its work, its story or issue and its
 * repository. Nothing reads it back; a task is found and stopped by its caller key and by the name
 * Porelo gives it.
 */
public final class TaskNames {

    /** The name of the board's assistant. */
    public static final String ASSISTANT = "Assistant";

    /** The most code points Porelo takes. */
    static final int MOST = 100;

    /** The most code points a part before the last keeps in a line that is too long. */
    private static final int MOST_BEFORE = 40;

    private static final String SEPARATOR = " · ";

    private static final String EVERY_REPOSITORY = "all repositories";

    /** The number at the end of a tracker's name, with the sign that no repository's name has. */
    private static final Pattern NUMBER = Pattern.compile("[^\\p{Alnum}._/\\s-][0-9]+$");

    /** What Porelo refuses in a name: control characters and the two separators of lines. */
    private static final Pattern BREAKS = Pattern.compile("[\\p{Cc}\\x{2028}\\x{2029}]+");

    private TaskNames() {}

    /**
     * The name of a plan's deputy.
     *
     * @param plan the plan's name
     * @return the name
     */
    public static String deputy(final String plan) {
        return line("Deputy", plan);
    }

    /**
     * The name of a plan's assistant.
     *
     * @param plan the plan's name
     * @return the name
     */
    public static String assistant(final String plan) {
        return line(ASSISTANT, plan);
    }

    /**
     * The name of an analysis's agent.
     *
     * @param stories the analysis's stories, each by its number
     * @param repository the one repository it reads, or null where it reads them all
     * @return the name
     */
    public static String analysis(final List<String> stories, final @Nullable String repository) {
        return line(
                "Analysis",
                stories.size() == 1 ? stories.getFirst() : stories.size() + " stories",
                repository == null ? EVERY_REPOSITORY : repository);
    }

    /**
     * The name of an offer's task: the working state it is started for, the one issue it works or
     * else its story, and its repository.
     *
     * @param offer the offer
     * @param board the board
     * @return the name
     */
    public static String offer(final Offer offer, final Board board) {
        final List<String> issues = offer.arguments().issues();
        final @Nullable Role role = offer.arguments().role();
        final String name = offer.arguments().repository();
        final @Nullable String key = RepositoryKeys.of(board).key(name);
        return line(
                offer.binding().state(),
                number(board, issues.size() == 1 ? issues.getFirst() : offer.binding().story()),
                role != null && role.workspace() == Role.Workspace.ALL_REPOSITORIES
                        ? EVERY_REPOSITORY
                        : key == null ? name : key);
    }

    /**
     * The number of a story or an issue as its tracker writes it.
     *
     * @param board the board
     * @param id the item's id
     * @return the number, such as #12, or the id where the tracker gives none
     */
    public static String number(final Board board, final String id) {
        final @Nullable ItemNames names =
                board.issue(id)
                        .map(Issue::names)
                        .or(() -> board.story(id).map(Story::names))
                        .orElse(null);
        return names == null
                ? id
                : Stream.of(names.shortName(), String.valueOf(names.mention()))
                        .map(NUMBER::matcher)
                        .filter(Matcher::find)
                        .map(Matcher::group)
                        .findFirst()
                        .orElse(id);
    }

    /**
     * One line Porelo takes. Where it is too long its last part, the repository, is cut; a part
     * before it is cut only where it alone would leave the last none.
     */
    private static String line(final String... parts) {
        final List<String> named =
                Stream.of(parts)
                        .map(part -> BREAKS.matcher(part).replaceAll(" ").strip())
                        .filter(part -> !part.isEmpty())
                        .toList();
        final String whole = String.join(SEPARATOR, named);
        if (whole.codePointCount(0, whole.length()) <= MOST) {
            return whole;
        }
        final List<String> cut = new ArrayList<>();
        named.subList(0, named.size() - 1).forEach(part -> cut.add(cut(part, MOST_BEFORE)));
        cut.add(named.getLast());
        return cut(String.join(SEPARATOR, cut), MOST);
    }

    private static String cut(final String text, final int most) {
        return text.codePointCount(0, text.length()) <= most
                ? text
                : text.substring(0, text.offsetByCodePoints(0, most - 1)).stripTrailing() + "…";
    }
}
