package org.fuin.porelo.planner.store.issues;

import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextEdit;

/**
 * The texts and ranks of a new story or issue, as every store that keeps the tracker's item shape
 * writes them: the body's sections, the one-line checks and the rank after the last item of a
 * priority.
 */
public final class NewItemTexts {

    private static final Pattern BREAKS = Pattern.compile("[\\p{Cntrl}\\u0085\\u2028\\u2029]");

    /** The sections only a person's answer, a blocker or an attachment writes. */
    private static final List<String> NOT_GIVEN =
            List.of("Operator decisions", IssueMapping.ALSO_NEEDS, "Attachments");

    private NewItemTexts() {}

    /**
     * A new issue's body: what must be true as its lead's paragraph followed by the task that
     * proposed it, or, for a text the lead cannot hold, the task's paragraph followed by a section
     * of its own; then its other parts. A text that opens with a section and holds What must be
     * true as one is the issue's whole body, each of its sections kept as its own. Refused in fixed
     * words when even a section cannot hold the text, and naming the part that cannot be held.
     *
     * @param issue what the person wrote
     * @return the body
     * @throws StoreException.NotSavable when the text cannot be held; for another part its cause is
     *     the {@link TextEdit.Refused} naming it
     */
    public static String issueBody(final NewIssue issue) {
        line(issue.title(), "the title of a new issue");
        final String what;
        try {
            what =
                    whole(issue.mustBeTrue())
                            ? wholeBody(issue.mustBeTrue())
                            : BodySections.read("").withWhatMustBeTrue(issue.mustBeTrue()).text();
        } catch (final BodySections.TooLong e) {
            throw tooLong();
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(
                    "",
                    "what must be true holds a heading of the first or second level or leaves a"
                            + " code block open");
        }
        final String proposedBy = issue.proposedBy();
        final String proposed = "Proposed by Porelo task `" + proposedBy + "`.";
        final String body;
        if (proposedBy == null) {
            body = what;
        } else if (BodySections.read(what)
                .section(BodySections.WHAT_MUST_BE_TRUE_SECTION)
                .isPresent()) {
            body = proposed + "\n\n" + what;
        } else {
            body = what.strip() + "\n\n" + proposed + "\n";
        }
        if (body.length() > BodySections.LONGEST) {
            throw tooLong();
        }
        if (BodySections.read(body).ambiguity().isPresent()) {
            throw new StoreException.NotSavable(
                    "", "what must be true would leave the new issue's sections unclear");
        }
        if (issue.parts().isEmpty()) {
            return body;
        }
        try {
            return BodySections.edited("", body, issue.rest());
        } catch (final TextEdit.Refused e) {
            // A store's refusal, so nothing of the issue is kept to be made later.
            final StoreException.NotSavable refused =
                    new StoreException.NotSavable("", String.valueOf(e.getMessage()));
            refused.initCause(e);
            throw refused;
        }
    }

    /** Whether a text opens with a section and holds What must be true as one. */
    private static boolean whole(final String text) {
        return text.strip().startsWith("## ")
                && text.length() <= BodySections.LONGEST
                && BodySections.read(text)
                        .section(BodySections.WHAT_MUST_BE_TRUE_SECTION)
                        .isPresent();
    }

    private static String wholeBody(final String text) {
        final BodySections body = BodySections.read(text.strip() + "\n");
        try {
            body.checkWhole();
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(
                    "", "the new issue's text cannot be kept in its sections: " + e.getMessage());
        }
        if (body.section(BodySections.WHAT_MUST_BE_TRUE_SECTION).orElse("").isBlank()) {
            throw new StoreException.NotSavable("", "what must be true is blank");
        }
        for (final String section : NOT_GIVEN) {
            if (body.section(section).isPresent()) {
                throw new StoreException.NotSavable(
                        "", "a new issue's text holds no section \"" + section + "\"");
            }
        }
        return body.text();
    }

    /**
     * A new story's body: its gain and its test as a carried story holds them, ending in a mark
     * that tells it from every story not made by the same request.
     *
     * @param idea the story; its issues are not read
     * @param marker the request's marker, one line, or empty for none
     * @return the body
     * @throws StoreException.NotSavable when a line is blank or breaks, or the priority is unknown
     */
    public static String storyBody(final NewIdea idea, final String marker) {
        line(idea.title(), "the title of a new story");
        line(idea.gain(), "what a user gains");
        line(idea.test(), "the test of a new story");
        priority(idea.priority());
        return "**What a user gains.** "
                + idea.gain().strip()
                + "\n\n**The test.** "
                + idea.test().strip()
                + "\n"
                + (marker.isEmpty() ? "" : "\n" + marker + "\n");
    }

    private static StoreException.NotSavable tooLong() {
        return new StoreException.NotSavable(
                "",
                "what must be true and the new issue's other text are longer than "
                        + BodySections.LONGEST
                        + " characters",
                "mustBeTrue");
    }

    /**
     * Refuses a priority none of {@link Story#PRIORITIES}.
     *
     * @param priority the priority
     * @return it
     * @throws StoreException.NotSavable when it is none of them
     */
    public static String priority(final String priority) {
        if (!Story.PRIORITIES.contains(priority)) {
            throw new StoreException.NotSavable("", "a priority is Highest to Lowest");
        }
        return priority;
    }

    /**
     * Refuses a blank text or one holding a line break or a control character.
     *
     * @param text the text
     * @param what what it is, in the refusal's words
     * @throws StoreException.NotSavable when it is no single line
     */
    public static void line(final String text, final String what) {
        if (text.isBlank() || BREAKS.matcher(text).find()) {
            throw new StoreException.NotSavable(
                    "", what + " is blank or holds a line break or a control character");
        }
    }

    /**
     * The highest rank among the items of a kind and priority; an item without a priority counts as
     * Medium, and a rank no number in range gives none to follow.
     *
     * @param items the items
     * @param options the store's options for the planner's priorities
     * @param story whether stories are counted, or issues
     * @param priority the priority
     * @return the highest rank, or 0 when none holds one
     */
    public static int highestRank(
            final Collection<ItemView> items,
            final PriorityOptions options,
            final boolean story,
            final String priority) {
        int most = 0;
        for (final ItemView item : items) {
            if (IssueMapping.isStory(item) != story) {
                continue;
            }
            // One without a priority the planner knows sorts as Medium, so it counts as Medium.
            final String its =
                    java.util.Objects.requireNonNullElse(
                            options.read(item.fields().get(FieldNames.PRIORITY)), "Medium");
            if (!priority.equals(its)) {
                continue;
            }
            try {
                final double rank =
                        Double.parseDouble(item.fields().getOrDefault(FieldNames.RANK, ""));
                if (Double.isFinite(rank) && rank >= 1 && rank <= IssueMapping.MOST_RANK) {
                    most = Math.max(most, (int) rank);
                }
            } catch (final NumberFormatException e) {
                // A rank no number sorts last and gives none to follow.
            }
        }
        return most;
    }
}
