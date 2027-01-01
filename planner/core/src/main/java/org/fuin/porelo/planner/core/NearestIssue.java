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
import org.jspecify.annotations.Nullable;

/**
 * Finds the finished issue most like another one, so an estimate can be held against what that one
 * took. Likeness is the number of different words their titles and texts share.
 */
public final class NearestIssue {

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");

    private static final Pattern NUMBER = Pattern.compile("([0-9]+)$");

    private final List<Measured> finished;

    /**
     * Reads the words of every finished, not rejected issue with figures once, for all issues asked
     * about.
     *
     * @param board the board that holds the finished issues
     */
    public NearestIssue(final Board board) {
        finished =
                board.issues().stream()
                        .filter(each -> Velocity.finished(board.workflow(), each.state()))
                        .filter(each -> taken(each.minutes()) || taken(each.tokens()))
                        .map(each -> new Measured(each, words(each)))
                        .toList();
    }

    /**
     * Answers the finished issue of the same repository, with minutes or new tokens taken, that
     * shares the most words with an issue; of several the one of the issue's own size, then the one
     * of the lowest number.
     *
     * @param issue the issue to estimate
     * @return the nearest one; empty where none shares a word
     */
    public Optional<Issue> of(final Issue issue) {
        final Set<String> wanted = words(issue);
        return finished.stream()
                .filter(each -> !each.issue().id().equals(issue.id()))
                .filter(each -> each.issue().repository().equals(issue.repository()))
                .map(each -> new Likeness(each.issue(), shared(wanted, each.words())))
                .filter(each -> each.words() > 0)
                .min(
                        Comparator.comparingLong((Likeness each) -> -each.words())
                                .thenComparing(
                                        each -> !Objects.equals(each.issue().size(), issue.size()))
                                .thenComparing(each -> number(each.issue().id()))
                                .thenComparing(each -> each.issue().id()))
                .map(Likeness::issue);
    }

    private record Measured(Issue issue, Set<String> words) {}

    private record Likeness(Issue issue, long words) {}

    private static boolean taken(final @Nullable Double figure) {
        return figure != null && figure > 0;
    }

    private static long shared(final Set<String> wanted, final Set<String> other) {
        return wanted.stream().filter(other::contains).count();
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
