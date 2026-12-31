package org.fuin.porelo.planner.store;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * A change of a story's or an issue's title, named parts of its text, second-level sections under a
 * heading of the person's own, loose paragraphs and topic labels: each part, section or paragraph
 * named is written or removed, every other byte of the text stays as it was, and a label outside
 * the topic labels stays on the item.
 *
 * @param kind whether a story or an issue is changed
 * @param title the new title, or null to leave it
 * @param written the parts to write, each with its new text without its lead or heading
 * @param removed the parts to remove with their lead or heading
 * @param labels the topic labels the item carries after the change, in the order of {@link
 *     TopicLabels#NAMES}, or null to leave its labels
 * @param sections the sections of the person's own headings to write or remove, in the order named
 * @param paragraphs the issue's loose paragraphs to rewrite or remove, named by their whole text
 * @param attachment the entry of the section Attachments to add or take out, or null for none
 * @param answered the entries of an issue's Open questions to take out, each by its whole words;
 *     one that stands there otherwise, twice or not at all stays
 */
public record TextEdit(
        Kind kind,
        @Nullable String title,
        Map<Part, String> written,
        Set<Part> removed,
        @Nullable List<String> labels,
        List<Section> sections,
        List<Paragraph> paragraphs,
        @Nullable AttachmentEdit attachment,
        List<String> answered) {

    /** The most characters a section's heading holds. */
    public static final int MOST_HEADING = 120;

    /**
     * A second-level section under a heading of the person's own, written or removed by its
     * heading.
     *
     * @param heading the heading's text after {@code ## }: one line of 1 to {@value #MOST_HEADING}
     *     characters, with no control character, no {@code #} and no space at either end
     * @param text the new text without the heading, or null to remove the section
     * @param as the new heading for an existing section, or null to keep its heading
     */
    public record Section(String heading, @Nullable String text, @Nullable String as) {

        /**
         * Checks the heading.
         *
         * @throws IllegalArgumentException for a heading outside its bounds
         */
        public Section {
            if (!heading(heading)) {
                throw new IllegalArgumentException("A section's heading is not a heading.");
            }
            if (as != null && (!heading(as) || text == null)) {
                throw new IllegalArgumentException(
                        "A section's rename needs a heading and a text.");
            }
        }

        /**
         * Writes or removes a section while keeping its heading.
         *
         * @param heading the heading's text
         * @param text the new text, or null to remove it
         */
        public Section(final String heading, final @Nullable String text) {
            this(heading, text, null);
        }

        /**
         * Tells whether a text can be the heading of a section.
         *
         * @param heading the text
         * @return whether it is one line of 1 to {@value TextEdit#MOST_HEADING} characters with no
         *     control character and no {@code #}, and no space at either end
         */
        public static boolean heading(final String heading) {
            final int length = heading.codePointCount(0, heading.length());
            return length >= 1
                    && length <= MOST_HEADING
                    && heading.indexOf('#') < 0
                    && heading.equals(heading.strip())
                    && heading.codePoints()
                            .noneMatch(
                                    point ->
                                            Character.isISOControl(point)
                                                    || point == 0x2028
                                                    || point == 0x2029);
        }
    }

    /**
     * An issue's loose paragraph, rewritten or removed by its exact text as read.
     *
     * @param text the whole paragraph, without its final line ending
     * @param now the replacement paragraph, or null to remove it
     */
    public record Paragraph(String text, @Nullable String now) {}

    /** What a text edit changes. */
    public enum Kind {
        /** A story. */
        STORY,
        /** An issue. */
        ISSUE
    }

    /** The named parts of a text, each of one or both kinds of item. */
    public enum Part {
        /** The first paragraph, which says what the issue or the story covers. */
        COVERS(false, Kind.ISSUE, Kind.STORY),
        /** One line on why the issue has its size. */
        WHY_THIS_SIZE(true, Kind.ISSUE),
        /** What must be true once the issue or the story is done. */
        WHAT_MUST_BE_TRUE(false, Kind.ISSUE, Kind.STORY),
        /** The plan. */
        PLAN(true, Kind.ISSUE, Kind.STORY),
        /** How the issue is judged done. */
        ACCEPTANCE(true, Kind.ISSUE, Kind.STORY),
        /** What a person must decide. */
        OPEN_QUESTIONS(true, Kind.ISSUE, Kind.STORY),
        /** What is still to be measured, read or confirmed. */
        TO_BE_CHECKED(true, Kind.ISSUE, Kind.STORY),
        /** What a stage found. */
        FINDINGS(true, Kind.ISSUE),
        /** What a user gains from the story. */
        GAIN(true, Kind.STORY),
        /** How the story is tested. */
        TEST(true, Kind.STORY);

        private final Set<Kind> of;

        private final boolean removable;

        Part(final boolean removable, final Kind first, final Kind... more) {
            this.of = EnumSet.of(first, more);
            this.removable = removable;
        }

        /**
         * Answers whether the part belongs to a kind of item.
         *
         * @param kind a story or an issue
         * @return whether an edit of that kind may name the part
         */
        public boolean isOf(final Kind kind) {
            return of.contains(kind);
        }

        /**
         * Answers whether the part may be removed; what an issue or a story covers and what must be
         * true of it may not.
         *
         * @return whether a removal is taken
         */
        public boolean removable() {
            return removable;
        }

        /**
         * Answers the part's heading as a refusal names it.
         *
         * @return its heading, or {@code covers} for the paragraph without a heading
         */
        public String heading() {
            return switch (this) {
                case COVERS -> "covers";
                case WHY_THIS_SIZE -> "Why this size";
                case WHAT_MUST_BE_TRUE -> "What must be true";
                case PLAN -> "Plan";
                case ACCEPTANCE -> "Acceptance";
                case OPEN_QUESTIONS -> "Open questions";
                case TO_BE_CHECKED -> "To be checked";
                case FINDINGS -> "Findings";
                case GAIN -> "What a user gains";
                case TEST -> "The test";
            };
        }
    }

    /** What prevents a part of a text from being written. */
    public enum Fault {
        /** A heading would open another part. */
        HEADING,
        /** A lead would open another paragraph. */
        LEAD,
        /** A paragraph or title contains a forbidden line break or is blank. */
        BLANK_LINE,
        /** A code fence is left open. */
        CODE_BLOCK,
        /** An HTML comment leaves the sections unclear. */
        HTML_COMMENT,
        /** An HTML block leaves the sections unclear. */
        OPEN_BLOCK,
        /** A title, part or body is outside its length bounds. */
        LENGTH,
        /** The body's sections cannot be told apart. */
        SECTIONS
    }

    /**
     * Copies the parts and checks that each belongs to the kind, none is both written and removed,
     * and none removed may not be.
     *
     * @throws IllegalArgumentException for a part of the other kind, written and removed at once,
     *     or not removable, a label outside the topic labels or named twice, a section named twice,
     *     a conflicting rename, a paragraph named twice, paragraphs in a story's edit, or answered
     *     entries beside Open questions written or removed
     */
    public TextEdit {
        if (labels != null) {
            labels = TopicLabels.topic(labels);
        }
        sections = List.copyOf(sections);
        final Set<String> headings = new java.util.HashSet<>();
        for (final Section section : sections) {
            final String as = section.as();
            if (!headings.add(section.heading()) || as != null && !headings.add(as)) {
                throw new IllegalArgumentException(
                        "A section is named twice or a rename conflicts.");
            }
        }
        paragraphs = List.copyOf(paragraphs);
        if (kind != Kind.ISSUE && !paragraphs.isEmpty()) {
            throw new IllegalArgumentException(
                    "Only an issue's text has editable loose paragraphs.");
        }
        final Set<String> texts = new java.util.HashSet<>();
        for (final Paragraph paragraph : paragraphs) {
            if (!texts.add(paragraph.text())) {
                throw new IllegalArgumentException("A loose paragraph is named twice.");
            }
        }
        answered = List.copyOf(answered);
        if (!answered.isEmpty()
                && (kind != Kind.ISSUE
                        || written.containsKey(Part.OPEN_QUESTIONS)
                        || removed.contains(Part.OPEN_QUESTIONS))) {
            throw new IllegalArgumentException(
                    "An answered entry is taken out of an issue's Open questions as they stand.");
        }
        written = written.isEmpty() ? Map.of() : Map.copyOf(new EnumMap<>(written));
        removed = removed.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(removed));
        for (final Part part : written.keySet()) {
            if (!part.isOf(kind) || removed.contains(part)) {
                throw new IllegalArgumentException("The part " + part + " is not written here.");
            }
        }
        for (final Part part : removed) {
            if (!part.isOf(kind) || !part.removable()) {
                throw new IllegalArgumentException("The part " + part + " is not removed here.");
            }
        }
    }

    /**
     * A change that names no loose paragraph.
     *
     * @param kind whether a story or an issue is changed
     * @param title the new title, or null to leave it
     * @param written the parts to write
     * @param removed the parts to remove
     * @param labels the topic labels after the change, or null to leave them
     * @param sections the sections to write, remove or rename
     */
    public TextEdit(
            final Kind kind,
            final @Nullable String title,
            final Map<Part, String> written,
            final Set<Part> removed,
            final @Nullable List<String> labels,
            final List<Section> sections) {
        this(kind, title, written, removed, labels, sections, List.of());
    }

    /**
     * A change of the title and named parts that leaves the labels.
     *
     * @param kind whether a story or an issue is changed
     * @param title the new title, or null to leave it
     * @param written the parts to write
     * @param removed the parts to remove
     */
    public TextEdit(
            final Kind kind,
            final @Nullable String title,
            final Map<Part, String> written,
            final Set<Part> removed) {
        this(kind, title, written, removed, null, List.of());
    }

    /**
     * A change of the title, named parts and labels that names no section.
     *
     * @param kind whether a story or an issue is changed
     * @param title the new title, or null to leave it
     * @param written the parts to write
     * @param removed the parts to remove
     * @param labels the topic labels the item carries after the change, or null to leave them
     */
    public TextEdit(
            final Kind kind,
            final @Nullable String title,
            final Map<Part, String> written,
            final Set<Part> removed,
            final @Nullable List<String> labels) {
        this(kind, title, written, removed, labels, List.of());
    }

    /**
     * A change that takes no answered entry out.
     *
     * @param kind whether a story or an issue is changed
     * @param title the new title, or null to leave it
     * @param written the parts to write
     * @param removed the parts to remove
     * @param labels the topic labels after the change, or null to leave them
     * @param sections the sections of the person's own headings to write or remove
     * @param paragraphs the loose paragraphs to rewrite or remove
     * @param attachment the entry of the section Attachments to add or take out, or null for none
     */
    public TextEdit(
            final Kind kind,
            final @Nullable String title,
            final Map<Part, String> written,
            final Set<Part> removed,
            final @Nullable List<String> labels,
            final List<Section> sections,
            final List<Paragraph> paragraphs,
            final @Nullable AttachmentEdit attachment) {
        this(kind, title, written, removed, labels, sections, paragraphs, attachment, List.of());
    }

    /**
     * A change that leaves the attachments.
     *
     * @param kind whether a story or an issue is changed
     * @param title the new title, or null to leave it
     * @param written the parts to write
     * @param removed the parts to remove
     * @param labels the topic labels after the change, or null to leave them
     * @param sections the sections of the person's own headings to write or remove
     * @param paragraphs the loose paragraphs to rewrite or remove
     */
    public TextEdit(
            final Kind kind,
            final @Nullable String title,
            final Map<Part, String> written,
            final Set<Part> removed,
            final @Nullable List<String> labels,
            final List<Section> sections,
            final List<Paragraph> paragraphs) {
        this(kind, title, written, removed, labels, sections, paragraphs, null);
    }

    /**
     * A change of one attachment's entry alone.
     *
     * @param kind whether a story or an issue is changed
     * @param attachment the entry to add or take out
     * @return the change
     */
    public static TextEdit of(final Kind kind, final AttachmentEdit attachment) {
        return new TextEdit(kind, null, Map.of(), Set.of(), null, List.of(), List.of(), attachment);
    }

    /**
     * Answers whether nothing is changed.
     *
     * @return whether no title, part, section, paragraph or labels are named
     */
    public boolean none() {
        return title == null
                && written.isEmpty()
                && removed.isEmpty()
                && sections.isEmpty()
                && paragraphs.isEmpty()
                && attachment == null
                && answered.isEmpty()
                && labels == null;
    }

    /**
     * Answers whether the title or body is changed.
     *
     * @return whether the title, a part, a section or a paragraph is named
     */
    public boolean text() {
        return title != null
                || !written.isEmpty()
                || !removed.isEmpty()
                || !sections.isEmpty()
                || !paragraphs.isEmpty()
                || attachment != null
                || !answered.isEmpty();
    }

    /**
     * The refusal of a text the store cannot write as asked, naming its part, the fault and at most
     * the first 200 characters of the offending line, each control or text-turning character in it
     * shown as U+FFFD.
     */
    public static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String item;

        private final String part;

        private final Fault fault;

        private final String found;

        /**
         * Names the item and why.
         *
         * @param item the story's or the issue's id
         * @param reason why, in fixed words
         */
        public Refused(final String item, final String reason) {
            this(item, "", Fault.SECTIONS, "", reason);
        }

        /**
         * Names the item, part and fault, repeating only the bounded offending line.
         *
         * @param item the story's or issue's id
         * @param part the heading, {@code title}, or empty when no one part is named
         * @param fault what is wrong
         * @param found the offending line; ignored for length and section faults
         * @param reason why, in fixed words
         */
        public Refused(
                final String item,
                final String part,
                final Fault fault,
                final String found,
                final String reason) {
            super(
                    (part.isEmpty() ? "" : part + ": ")
                            + reason
                            + (excerpt(fault, found).isEmpty()
                                    ? ""
                                    : " Found: " + excerpt(fault, found)));
            this.item = item;
            this.part = part;
            this.fault = fault;
            this.found = excerpt(fault, found);
        }

        private static String excerpt(final Fault fault, final String found) {
            if (fault == Fault.LENGTH || fault == Fault.SECTIONS) {
                return "";
            }
            // Each control or text-turning character stands as U+FFFD, so the answer repeats none.
            return found.split("\\R", 2)[0]
                    .codePoints()
                    .limit(200)
                    .map(
                            point ->
                                    Character.isISOControl(point)
                                                    || Character.getType(point) == Character.FORMAT
                                            ? 0xFFFD
                                            : point)
                    .collect(
                            StringBuilder::new,
                            StringBuilder::appendCodePoint,
                            StringBuilder::append)
                    .toString();
        }

        /**
         * @return the affected heading, title, or empty when no one part is named
         */
        public String part() {
            return part;
        }

        /**
         * @return what prevents the write
         */
        public Fault fault() {
            return fault;
        }

        /**
         * @return at most the first 200 characters of the offending line, control and text-turning
         *     characters shown as U+FFFD
         */
        public String found() {
            return found;
        }

        /**
         * Answers the item refused.
         *
         * @return the story's or the issue's id
         */
        public String item() {
            return item;
        }
    }
}
