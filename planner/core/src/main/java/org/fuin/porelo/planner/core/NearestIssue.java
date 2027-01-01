package org.fuin.porelo.planner.core;

import java.math.BigInteger;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;

/**
 * Finds the finished issue most like another one, so an estimate can be held against what that one
 * took. Likeness is the number of different words their titles and texts share.
 */
public final class NearestIssue {

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");

    private static final Pattern NUMBER = Pattern.compile("([0-9]+)$");

    private NearestIssue() {}

    /**
     * Answers the finished issue of the same repository, with minutes taken and not rejected, that
     * shares the most words with an issue; of several the one of the issue's own size, then the one
     * of the lowest number.
     *
     * @param issue the issue to estimate
     * @param board the board that holds the finished issues
     * @return the nearest one; empty where none shares a word
     */
    public static Optional<Issue> of(final Issue issue, final Board board) {
        final Set<String> wanted = words(issue);
        return board.issues().stream()
                .filter(each -> !each.id().equals(issue.id()))
                .filter(each -> each.repository().equals(issue.repository()))
                .filter(each -> Velocity.measured(board.workflow(), each))
                .map(each -> new Likeness(each, shared(wanted, each)))
                .filter(each -> each.words() > 0)
                .min(
                        Comparator.comparingLong((Likeness each) -> -each.words())
                                .thenComparing(
                                        each -> !Objects.equals(each.issue().size(), issue.size()))
                                .thenComparing(each -> number(each.issue().id()))
                                .thenComparing(each -> each.issue().id()))
                .map(Likeness::issue);
    }

    private record Likeness(Issue issue, long words) {}

    private static long shared(final Set<String> wanted, final Issue other) {
        return words(other).stream().filter(wanted::contains).count();
    }

    private static Set<String> words(final Issue issue) {
        final Set<String> words = new HashSet<>();
        for (final String text : List.of(issue.title(), issue.text())) {
            final Matcher found = WORD.matcher(text.toLowerCase(Locale.ROOT));
            while (found.find()) {
                words.add(found.group());
            }
        }
        return words;
    }

    /** The number an id ends with; an id that ends with none has 0. */
    private static BigInteger number(final String id) {
        final Matcher found = NUMBER.matcher(id);
        return found.find() ? new BigInteger(found.group(1)) : BigInteger.ZERO;
    }
}
