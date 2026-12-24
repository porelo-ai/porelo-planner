package org.fuin.porelo.planner.store;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * What a project's tracker takes of an item, as its adapter declares it: how long its texts and how
 * many its links may be, and the priorities it has. A limit the adapter leaves out is not checked
 * by the planner, so the tracker's own refusal counts. Whatever the tracker takes, the planner
 * reads no request beyond {@link #TITLE}, {@link #TEXT} and {@link #LIST}, since it reads a request
 * before it knows the request's project.
 *
 * @param tracker the tracker's name to show to a person, or null for a store no adapter serves
 * @param title the most characters of an item's title, or null when none are named
 * @param text the most characters of an item's whole text, or null when none are named
 * @param comment the most characters of one comment, or null when none are named
 * @param children the most issues below one parent, or null when none are named
 * @param blockers the most blockers of one issue, or null when none are named
 * @param labels the most labels of one item, or null when none are named
 * @param labelName the most characters of a label's name, or null when none are named
 * @param priorities the priorities the tracker has, the highest first; empty where it has none
 * @param attachments what it takes and serves as attachments, or null when the board takes none
 */
public record Takes(
        @Nullable String tracker,
        @Nullable Integer title,
        @Nullable Integer text,
        @Nullable Integer comment,
        @Nullable Integer children,
        @Nullable Integer blockers,
        @Nullable Integer labels,
        @Nullable Integer labelName,
        List<String> priorities,
        @Nullable AttachmentLimits attachments) {

    /** The most characters of a title the planner reads from a request. */
    public static final int TITLE = 1_000;

    /** The most characters of a text or a comment the planner reads from a request. */
    public static final int TEXT = 262_144;

    /** The most entries of a list the planner reads from a request. */
    public static final int LIST = 1_000;

    /**
     * The priority the planner fills in where none was chosen; a tracker without it keeps the item
     * without a priority, so this one is never refused in an idea, which always names one.
     */
    public static final String FILLED_IN = "Medium";

    /** A store without a tracker's limits, which keeps each of the planner's priorities. */
    public static final Takes ALL =
            new Takes(null, null, null, null, null, null, null, null, Story.PRIORITIES);

    /**
     * Copies the priorities.
     *
     * @throws IllegalArgumentException for a limit below one, or priorities that are not some of
     *     {@link Story#PRIORITIES} in their order
     */
    public Takes {
        for (final Integer limit :
                java.util.Arrays.asList(
                        title, text, comment, children, blockers, labels, labelName)) {
            if (limit != null && limit < 1) {
                throw new IllegalArgumentException("A tracker's limit is below one");
            }
        }
        priorities = List.copyOf(priorities);
        if (!Story.PRIORITIES.stream().filter(priorities::contains).toList().equals(priorities)) {
            throw new IllegalArgumentException("Not the planner's priorities, the highest first");
        }
    }

    /**
     * The limits of a tracker that takes no attachments.
     *
     * @param tracker the tracker's name, or null
     * @param title the most characters of a title, or null
     * @param text the most characters of a text, or null
     * @param comment the most characters of a comment, or null
     * @param children the most issues below one parent, or null
     * @param blockers the most blockers of one issue, or null
     * @param labels the most labels of one item, or null
     * @param labelName the most characters of a label's name, or null
     * @param priorities the priorities the tracker has, the highest first
     */
    public Takes(
            final @Nullable String tracker,
            final @Nullable Integer title,
            final @Nullable Integer text,
            final @Nullable Integer comment,
            final @Nullable Integer children,
            final @Nullable Integer blockers,
            final @Nullable Integer labels,
            final @Nullable Integer labelName,
            final List<String> priorities) {
        this(
                tracker,
                title,
                text,
                comment,
                children,
                blockers,
                labels,
                labelName,
                priorities,
                null);
    }

    /**
     * The same limits with the priorities given.
     *
     * @param has the priorities the tracker has, the highest first
     * @return the limits with them
     */
    public Takes withPriorities(final List<String> has) {
        return has.equals(priorities)
                ? this
                : new Takes(
                        tracker,
                        title,
                        text,
                        comment,
                        children,
                        blockers,
                        labels,
                        labelName,
                        has,
                        attachments);
    }

    /**
     * The most of something the planner takes for this tracker, with the words that name whose
     * bound it is.
     *
     * @param most the most taken
     * @param tracker the name of the tracker whose limit it is, or null for the planner's own bound
     */
    public record Most(int most, @Nullable String tracker) {

        /**
         * The words after the number in a refusal.
         *
         * @return the words naming the tracker whose limit it is, or empty for the planner's own
         */
        public String by() {
            return tracker == null ? "" : ", the most " + tracker + " takes";
        }

        /**
         * What a text over the bound is, for the end of a sentence.
         *
         * @return the words, such as {@code longer than the 256 characters Tracker takes}
         */
        public String longer() {
            return "longer than "
                    + (tracker == null
                            ? most + " characters"
                            : "the " + most + " characters " + tracker + " takes");
        }

        /**
         * The bound of a text, for the middle of a sentence.
         *
         * @return the words, such as {@code 1 to 256 characters, the most Tracker takes,}
         */
        public String characters() {
            return "1 to " + most + " characters" + (tracker == null ? "" : by() + ",");
        }

        /**
         * Whether a text is within the bound.
         *
         * @param text the text
         * @return true when it has no more code points than are taken
         */
        public boolean holds(final String text) {
            return text.codePointCount(0, text.length()) <= most;
        }
    }

    /**
     * The most characters a title may have.
     *
     * @return the tracker's limit, or the planner's own bound where that is lower or none is named
     */
    public Most mostTitle() {
        return most(title, TITLE);
    }

    /**
     * The most characters an item's text may have.
     *
     * @return the tracker's limit, or the planner's own bound where that is lower or none is named
     */
    public Most mostText() {
        return most(text, TEXT);
    }

    /**
     * The most characters a comment may have.
     *
     * @return the tracker's limit, or the planner's own bound where that is lower or none is named
     */
    public Most mostComment() {
        return most(comment, TEXT);
    }

    /**
     * The most issues that may stand below one parent.
     *
     * @return the tracker's limit, or the planner's own bound where that is lower or none is named
     */
    public Most mostChildren() {
        return most(children, LIST);
    }

    /**
     * The most blockers an issue may have.
     *
     * @return the tracker's limit, or the planner's own bound where that is lower or none is named
     */
    public Most mostBlockers() {
        return most(blockers, LIST);
    }

    /**
     * Answers why a priority cannot be set, before anything is saved.
     *
     * @param priority the priority asked
     * @return the words of the refusal, or empty for one the tracker has
     */
    public Optional<String> lacks(final String priority) {
        if (priorities.contains(priority)) {
            return Optional.empty();
        }
        final String name = tracker == null ? "the tracker" : tracker;
        if (priorities.isEmpty()) {
            return Optional.of(
                    Character.toUpperCase(name.charAt(0))
                            + name.substring(1)
                            + " has no priorities.");
        }
        final int last = priorities.size() - 1;
        return Optional.of(
                "A priority on "
                        + name
                        + " is "
                        + (last == 0
                                ? priorities.getFirst()
                                : String.join(", ", priorities.subList(0, last))
                                        + " or "
                                        + priorities.get(last))
                        + ".");
    }

    private Most most(final @Nullable Integer limit, final int own) {
        return limit == null || limit > own
                ? new Most(own, null)
                : new Most(limit, Objects.requireNonNullElse(tracker, "the tracker"));
    }
}
