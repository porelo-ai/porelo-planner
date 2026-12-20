package org.fuin.porelo.planner.core;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The parameters a task is started with, as the planner hands them to Porelo's Start: every value
 * of a name in a list, a one-value parameter a list of one. Only the two names the planner orders
 * are allowed, so a value never reaches Start under a name its project file does not declare.
 */
public final class StartParameters {

    /** The tracker's issues a task owns, each {@code <owner>/<repository>#<number>}. */
    public static final String ISSUE = "ISSUE";

    /** The phase of the project's workflow the task works in. */
    public static final String PHASE = "PHASE";

    /** The most issues one task names, as many as Start takes values of a list. */
    public static final int MOST_ISSUES = 16;

    private static final Pattern ISSUE_VALUE =
            Pattern.compile(
                    "(?![^#]*\\.\\.)[A-Za-z0-9][A-Za-z0-9._-]*/[a-z0-9][a-z0-9._-]{0,99}"
                            + "#[1-9][0-9]{0,8}");

    private static final Pattern UNSOUND =
            Pattern.compile("[\\u0000-\\u001F\\u007F-\\u009F\\u2028\\u2029]");

    private StartParameters() {}

    /**
     * Refuses parameters Start would not take, and copies them in the order ISSUE, PHASE.
     *
     * @param parameters the values by name, empty for none
     * @return the same values, unchangeable
     * @throws IllegalArgumentException if a name is not allowed, ISSUE does not hold 1 to 16
     *     distinct issues with their owner, PHASE does not hold one line of 1 to 64 characters, or
     *     only one of the two is named
     */
    public static Map<String, List<String>> checked(final Map<String, List<String>> parameters) {
        if (parameters.isEmpty()) {
            return Map.of();
        }
        if (!parameters.keySet().equals(java.util.Set.of(ISSUE, PHASE))) {
            throw new IllegalArgumentException("Parameters name exactly ISSUE and PHASE");
        }
        final List<String> issues = List.copyOf(parameters.get(ISSUE));
        if (issues.isEmpty()
                || issues.size() > MOST_ISSUES
                || new LinkedHashSet<>(issues).size() != issues.size()) {
            throw new IllegalArgumentException(
                    "ISSUE names 1 to " + MOST_ISSUES + " issues, each once");
        }
        for (final String issue : issues) {
            if (issue.length() > 200 || !ISSUE_VALUE.matcher(issue).matches()) {
                throw new IllegalArgumentException(
                        "Not a tracker's issue with its owner, " + issue.length() + " characters");
            }
        }
        final List<String> phases = List.copyOf(parameters.get(PHASE));
        if (phases.size() != 1 || !phase(phases.getFirst())) {
            throw new IllegalArgumentException(
                    "PHASE is one name of one line and at most 64 characters");
        }
        final Map<String, List<String>> ordered = new LinkedHashMap<>();
        ordered.put(ISSUE, issues);
        ordered.put(PHASE, phases);
        return java.util.Collections.unmodifiableMap(ordered);
    }

    /**
     * Whether a text is a phase's name Start takes: not blank, one line, at most 64 characters.
     *
     * @param phase the name
     * @return whether Start takes it
     */
    public static boolean phase(final String phase) {
        return !phase.isBlank() && phase.length() <= 64 && !UNSOUND.matcher(phase).find();
    }

    /**
     * Answers an issue's reference within the project, its owner left off.
     *
     * @param issue the issue with its owner, {@code <owner>/<repository>#<number>}
     * @return {@code <repository>#<number>}
     */
    public static String reference(final String issue) {
        return issue.substring(issue.indexOf('/') + 1);
    }
}
