package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.fuin.porelo.planner.analysis.IssueWrites.Difference;
import org.fuin.porelo.planner.analysis.IssueWrites.Known;
import org.fuin.porelo.planner.analysis.IssueWrites.Part;
import org.fuin.porelo.planner.analysis.Story;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.jspecify.annotations.Nullable;

/**
 * The parts of issues somebody changed since an analysis began and that writing it would write
 * over. They are told by their values, since a move or a label changes an issue's version too.
 */
final class Differences {

    private Differences() {}

    /**
     * Compares what is written into each issue with the board.
     *
     * @param board the board
     * @param writes what is written, by issue and part
     * @param known what is known of each issue, by issue
     * @return each part whose value is neither the one the analysis began with, nor the one its own
     *     last save wrote, nor the one to write
     */
    static List<Difference> of(
            final Board board,
            final Map<String, Map<Part, String>> writes,
            final Map<String, Known> known) {
        final List<Difference> differences = new ArrayList<>();
        writes.forEach(
                (id, parts) ->
                        board.issue(id)
                                .ifPresent(issue -> add(differences, issue, parts, known.get(id))));
        return differences;
    }

    private static void add(
            final List<Difference> differences,
            final Issue issue,
            final Map<Part, String> parts,
            final @Nullable Known known) {
        final Story.@Nullable Issue began = known == null ? null : known.began();
        final Map<Part, String> own = known == null ? Map.of() : known.own();
        for (final Part part : Part.values()) {
            final String writes = parts.get(part);
            if (writes == null) {
                continue;
            }
            final String now = held(part, issue.text(), issue.size(), issue.estimate());
            final String wrote = own.get(part);
            if (same(now, writes)
                    || wrote != null && same(now, wrote)
                    || began != null && same(now, held(part, began))) {
                continue;
            }
            differences.add(new Difference(issue.id(), part, now, writes));
        }
    }

    private static @Nullable String held(final Part part, final Story.Issue began) {
        final Integer estimate = began.estimate();
        final Double exact = began.exact();
        return held(
                part,
                began.text(),
                began.size(),
                exact != null || estimate == null ? exact : Double.valueOf(estimate));
    }

    private static @Nullable String held(
            final Part part,
            final String text,
            final @Nullable String size,
            final @Nullable Double estimate) {
        return switch (part) {
            case SIZE -> size;
            case ESTIMATE -> estimate == null ? null : digits(estimate);
            case PLAN -> section(text, TextEdit.Part.PLAN);
            case ACCEPTANCE -> section(text, TextEdit.Part.ACCEPTANCE);
            case TO_BE_CHECKED -> section(text, TextEdit.Part.TO_BE_CHECKED);
        };
    }

    /** An empty section holds nothing somebody wrote. */
    private static @Nullable String section(final String text, final TextEdit.Part part) {
        final Optional<String> section = BodySections.read(text).section(part.heading());
        return section.filter(held -> !held.isBlank()).orElse(null);
    }

    private static String digits(final double estimate) {
        final long whole = (long) estimate;
        return whole == estimate ? Long.toString(whole) : Double.toString(estimate);
    }

    /**
     * Whether both read the same but for line ends, the blank lines around them and a heading that
     * an acceptance writes as text.
     */
    private static boolean same(final @Nullable String one, final @Nullable String other) {
        return Objects.equals(plain(one), plain(other));
    }

    private static @Nullable String plain(final @Nullable String text) {
        return text == null
                ? null
                : BodySections.headingsAsText(text.replace("\r\n", "\n").replace('\r', '\n'));
    }
}
