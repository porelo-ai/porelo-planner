package org.fuin.porelo.planner.store;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * What a stage hands back for its issues, which the store saves with each issue's new state in one
 * save, so no task writes the store's format itself: an analysis or an estimate writes each issue's
 * result, a readiness check only moves each issue and keeps why one is not ready.
 *
 * @param kind what the stage hands back
 * @param issues each issue's result, one per issue; none for a readiness check
 * @param verdicts each issue's verdict, one per issue, for a readiness check alone
 */
public record StageResult(Kind kind, List<ForIssue> issues, List<Verdict> verdicts) {

    /**
     * What a stage hands back instead of pushing: a file of its result, which the planner saves
     * through its store before the issue moves on.
     */
    public enum Kind {
        /** An analysis: each issue's plan, size and what is still to be checked. */
        ANALYSIS("analysis.json"),
        /** An estimate: each issue's size and minutes. */
        ESTIMATE("estimate.json"),
        /**
         * A readiness check: whether each issue names a plan, a size and its blockers; a ready
         * issue moves to the rule's done state, one not ready back to the rule's one from state.
         */
        READINESS("readiness.json");

        private final String file;

        Kind(final String file) {
            this.file = file;
        }

        /**
         * Answers the plain name of the file the task writes its result to.
         *
         * @return the file's name, without a directory
         */
        public String file() {
            return file;
        }
    }

    /** The sizes a stage may give; a dash means none was given and is no result. */
    public static final List<String> SIZES = List.of("XS", "S", "M", "L", "XL");

    /** The most minutes an estimate may name. */
    public static final int MOST_MINUTES = 100_000;

    /** A first- or second-level heading, which would open a section of its own. */
    private static final Pattern HEADING = Pattern.compile("#{1,2}(\\s.*)?");

    /** A code block's opening line: three backticks and at most a plain language name. */
    private static final Pattern OPENING = Pattern.compile("```[A-Za-z0-9_+.-]*");

    /**
     * Copies the issues and the verdicts and refuses none, one issue twice, an estimate without
     * minutes, a readiness check with a result of an issue and any other kind with a verdict.
     *
     * @throws IllegalArgumentException when the result is not one the store can save
     */
    public StageResult {
        issues = List.copyOf(issues);
        verdicts = List.copyOf(verdicts);
        final boolean readiness = kind == Kind.READINESS;
        if (readiness ? !issues.isEmpty() : !verdicts.isEmpty()) {
            throw new IllegalArgumentException(
                    readiness
                            ? "A readiness check gives verdicts, no issue's result"
                            : "Only a readiness check gives verdicts");
        }
        if (issues.isEmpty() && verdicts.isEmpty()) {
            throw new IllegalArgumentException("The result names no issue");
        }
        final Set<String> ids = new HashSet<>();
        for (final ForIssue issue : issues) {
            if (!ids.add(issue.id())) {
                throw new IllegalArgumentException("The result names " + issue.id() + " twice");
            }
            if (kind == Kind.ESTIMATE && issue.estimateMinutes() == null) {
                throw new IllegalArgumentException(
                        "The estimate of " + issue.id() + " names no minutes");
            }
        }
        for (final Verdict verdict : verdicts) {
            if (!ids.add(verdict.id())) {
                throw new IllegalArgumentException("The result names " + verdict.id() + " twice");
            }
        }
    }

    /**
     * A result of an analysis or an estimate, which gives no verdict.
     *
     * @param kind what the stage hands back
     * @param issues each issue's result, one per issue
     */
    public StageResult(final Kind kind, final List<ForIssue> issues) {
        this(kind, issues, List.of());
    }

    /**
     * Answers the result of one of its issues alone.
     *
     * @param id the issue's id
     * @return the result that names this issue alone
     * @throws IllegalArgumentException when the result does not name the issue
     */
    public StageResult only(final String id) {
        return new StageResult(
                kind,
                issues.stream().filter(issue -> issue.id().equals(id)).toList(),
                verdicts.stream().filter(verdict -> verdict.id().equals(id)).toList());
    }

    /**
     * Answers every issue the result names, in its order.
     *
     * @return the issues' ids
     */
    public List<String> ids() {
        return java.util.stream.Stream.concat(
                        issues.stream().map(ForIssue::id), verdicts.stream().map(Verdict::id))
                .toList();
    }

    /**
     * One issue's verdict of a readiness check: the state it moves to, and why when it is not
     * ready.
     *
     * @param id the issue's id
     * @param from the working state the check completes, in which the issue must still stand
     * @param to the open state it moves to: the rule's done state when ready, else the state it
     *     came from
     * @param reason why it is not ready, kept with the issue; null when it is ready
     */
    public record Verdict(String id, String from, String to, @Nullable String reason) {

        /**
         * Checks the id, the states and the reason, which is held to what a kept reason may be.
         *
         * @throws IllegalArgumentException for a value the store cannot write as it stands
         */
        public Verdict {
            Ids.issue(id);
            line(from, "Its from state");
            line(to, "Its to state");
            if (reason != null) {
                final String refused = Writes.Reason.refusal(reason);
                if (refused != null) {
                    throw new IllegalArgumentException(id + ": " + refused);
                }
            }
        }
    }

    /**
     * One issue's result.
     *
     * @param id the issue's id
     * @param from the working state the stage completes, in which the issue must still stand
     * @param to the open state it moves to
     * @param plan the plan's text in the store's format, or null when the stage writes none
     * @param size its size, one of {@link #SIZES}
     * @param sizeWhy one line on why it has that size
     * @param estimateMinutes the minutes it is estimated at, or null when the stage gives none
     * @param toBeChecked what is still to be checked, one line each
     * @param findings what the stage found, one line each
     */
    public record ForIssue(
            String id,
            String from,
            String to,
            @Nullable String plan,
            String size,
            String sizeWhy,
            @Nullable Integer estimateMinutes,
            List<String> toBeChecked,
            List<String> findings) {

        /**
         * Checks the id, the size, the minutes and each text, and copies the lists; a plan's line
         * breaks are made line feeds.
         *
         * @throws IllegalArgumentException for a value the store cannot write as it stands
         */
        public ForIssue {
            Ids.issue(id);
            line(from, "Its from state");
            line(to, "Its to state");
            if (!SIZES.contains(size)) {
                throw new IllegalArgumentException(id + ": the size is none of " + SIZES);
            }
            line(sizeWhy, id + ": why it has its size");
            if (estimateMinutes != null
                    && (estimateMinutes < 1 || estimateMinutes > MOST_MINUTES)) {
                throw new IllegalArgumentException(
                        id + ": the estimate is not between 1 and " + MOST_MINUTES + " minutes");
            }
            toBeChecked = List.copyOf(toBeChecked);
            findings = List.copyOf(findings);
            toBeChecked.forEach(item -> item(item, id + ": a line to be checked"));
            findings.forEach(item -> item(item, id + ": a finding"));
            if (plan != null) {
                plan = plan.replace("\r\n", "\n");
                checkPlan(plan, id);
            }
        }
    }

    /** Refuses a blank text and one that breaks its line. */
    private static void line(final String text, final String what) {
        if (text.isBlank() || text.chars().anyMatch(StageResult::breaks)) {
            throw new IllegalArgumentException(what + " is blank or not one line");
        }
    }

    /** Refuses an item that is not one line or that would read as a heading. */
    private static void item(final String text, final String what) {
        line(text, what);
        if (text.startsWith("#")) {
            throw new IllegalArgumentException(what + " starts with #");
        }
    }

    /**
     * Refuses a plan that is blank, holds a lone carriage return, opens a section of its own
     * outside a code block, or leaves a code block open, which would swallow the sections below. A
     * code block opens with three backticks and a plain language name at the line's start and
     * closes with three backticks alone; any other line that reads as a fence or a first- or
     * second-level heading, at any indentation, is refused, so the file reads as checked.
     */
    private static void checkPlan(final String plan, final String id) {
        if (plan.isBlank() || plan.chars().anyMatch(c -> breaks(c) && c != '\n')) {
            throw new IllegalArgumentException(id + ": the plan is blank or breaks lines oddly");
        }
        boolean fenced = false;
        for (final String line : plan.split("\n", -1)) {
            final String bare = line.stripLeading();
            final boolean fence = bare.startsWith("```") || bare.startsWith("~~~");
            if (fenced ? line.equals("```") : OPENING.matcher(line).matches()) {
                fenced = !fenced;
            } else if (fence || !fenced && HEADING.matcher(bare).matches()) {
                throw new IllegalArgumentException(
                        id
                                + ": the plan holds a heading or a code fence that would open a"
                                + " section of its own or leave a code block open");
            }
        }
        if (fenced) {
            throw new IllegalArgumentException(id + ": the plan leaves a code block open");
        }
    }

    private static boolean breaks(final int c) {
        return c == '\n' || c == '\r' || c == 0x85 || c == 0x2028 || c == 0x2029;
    }
}
