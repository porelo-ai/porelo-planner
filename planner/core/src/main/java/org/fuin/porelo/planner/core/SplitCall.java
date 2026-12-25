package org.fuin.porelo.planner.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A split of a story as a plan's assistant asks for it.
 *
 * @param story the story's id
 * @param issues the new issues, in the order they are made
 * @param reason the assistant's words why
 * @param seen the plan's revision it saw
 */
public record SplitCall(String story, List<Issue> issues, String reason, long seen) {

    private static final int MOST_ISSUES = 100;
    private static final int MOST_TITLE = 1000;
    private static final int MOST_TEXT = 262_144;
    private static final int MOST_MINUTES = 100_000;
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,99}");

    /** Copies the issues. */
    public SplitCall {
        issues = List.copyOf(issues);
    }

    /**
     * One new issue.
     *
     * @param title its title
     * @param mustBeTrue the paragraph its text opens with
     * @param minutes its estimate
     * @param repository the repository it is made in
     */
    public record Issue(String title, String mustBeTrue, long minutes, String repository) {}

    /** What is out of its bounds, or null. */
    @Nullable String fault() {
        if (issues.isEmpty() || issues.size() > MOST_ISSUES) {
            return "A split names 1 to " + MOST_ISSUES + " issues.";
        }
        for (final Issue issue : issues) {
            if (outside(issue.title(), MOST_TITLE)) {
                return "An issue's title has 1 to " + MOST_TITLE + " characters.";
            }
            if (outside(issue.mustBeTrue(), MOST_TEXT)) {
                return "What must be true has 1 to " + MOST_TEXT + " characters.";
            }
            if (issue.minutes() < 1 || issue.minutes() > MOST_MINUTES) {
                return "An issue's estimate is 1 to " + MOST_MINUTES + " minutes.";
            }
            if (!NAME.matcher(issue.repository()).matches() || issue.repository().contains("..")) {
                return "An issue names a repository of the project.";
            }
        }
        return null;
    }

    private static boolean outside(final String text, final int most) {
        return text.isEmpty() || text.codePointCount(0, text.length()) > most;
    }

    /** The estimates' sum. */
    long minutes() {
        return issues.stream().mapToLong(Issue::minutes).sum();
    }

    /** Names the call by all it holds, each member with its length, so no two read alike. */
    String digest() {
        final StringBuilder text = new StringBuilder();
        add(text, story);
        add(text, reason);
        add(text, Long.toString(seen));
        for (final Issue issue : issues) {
            add(text, issue.title());
            add(text, issue.mustBeTrue());
            add(text, Long.toString(issue.minutes()));
            add(text, issue.repository());
        }
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from the runtime", e);
        }
    }

    private static void add(final StringBuilder text, final String member) {
        text.append(member.length()).append(':').append(member);
    }

    /** Names the members, never a value. */
    @Override
    public String toString() {
        return "SplitCall[story, issues, reason, seen]";
    }
}
