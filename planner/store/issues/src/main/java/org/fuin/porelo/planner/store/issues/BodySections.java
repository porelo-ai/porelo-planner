package org.fuin.porelo.planner.store.issues;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.jspecify.annotations.Nullable;

/**
 * An issue's or a story's body on the tracker, read as its parts: the leading paragraphs ({@code
 * covers}, <em>Why this size</em>, <em>What must be true</em>, a story's <em>What a user gains</em>
 * and <em>The test</em>) and its second-level sections. A part is overwritten, added or removed,
 * and every other byte of the body stays as it was, its line endings too.
 */
public final class BodySections {

    /** The longest body the planner reads and writes, its own bound beside the tracker's limit. */
    public static final int LONGEST = Takes.TEXT;

    private static final Takes.Most OWN = new Takes.Most(LONGEST, null);

    /**
     * The heading of what must be true written as a section, for a text of more than one paragraph
     * that the lead cannot hold.
     */
    public static final String WHAT_MUST_BE_TRUE_SECTION = "What must be true";

    /** The heading of the section whose entries link the item's attachments. */
    private static final String ATTACHMENTS = "Attachments";

    /**
     * The parts a stage result or the mapping writes, in the order the issue skeleton puts them.
     */
    public enum Part {
        /** The first paragraph, which says what the issue covers. */
        COVERS(null),
        /** One line on why it has its size. */
        WHY_THIS_SIZE("**Why this size.**"),
        /** What must be true once it is done. */
        WHAT_MUST_BE_TRUE("**What must be true.**"),
        /** What a user gains from a story. */
        GAIN("**What a user gains.**"),
        /** How a story is tested. */
        TEST("**The test.**"),
        /** The plan. */
        PLAN("Plan"),
        /** How it is judged done. */
        ACCEPTANCE("Acceptance"),
        /** What a person must decide. */
        OPEN_QUESTIONS("Open questions"),
        /** What is still to be measured, read or confirmed. */
        TO_BE_CHECKED("To be checked"),
        /** What a stage found. */
        FINDINGS("Findings");

        private final @Nullable String label;

        Part(final @Nullable String label) {
            this.label = label;
        }

        private boolean leading() {
            return ordinal() < PLAN.ordinal();
        }

        /**
         * The part a text edit names.
         *
         * @param part the text edit's part
         * @return the body's part of that name
         */
        public static Part of(final TextEdit.Part part) {
            return switch (part) {
                case COVERS -> COVERS;
                case WHY_THIS_SIZE -> WHY_THIS_SIZE;
                case WHAT_MUST_BE_TRUE -> WHAT_MUST_BE_TRUE;
                case GAIN -> GAIN;
                case TEST -> TEST;
                case PLAN -> PLAN;
                case ACCEPTANCE -> ACCEPTANCE;
                case OPEN_QUESTIONS -> OPEN_QUESTIONS;
                case TO_BE_CHECKED -> TO_BE_CHECKED;
                case FINDINGS -> FINDINGS;
            };
        }

        private String label() {
            return java.util.Objects.requireNonNull(label);
        }

        /** The label without its emphasis and stop, as a message names it. */
        private String named() {
            return label().replace("*", "").replace(".", "");
        }
    }

    /** The refusal of a body longer than the planner reads or its tracker takes. */
    public static final class TooLong extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        private TooLong(final Takes.Most most) {
            super("The item's whole text would be " + most.longer());
        }
    }

    /**
     * The refusal to write a body whose sections cannot be told apart for certain. Its message says
     * the first thing a person must repair, naming lines by their number and sections only by the
     * skeleton's names, never by the body's own text.
     */
    public static final class Ambiguous extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        /** What to repair. */
        private final String repair;

        private Ambiguous(final String repair) {
            super("The body's sections cannot be told apart for certain: " + repair);
            this.repair = repair;
        }

        /**
         * Answers what a person must repair first.
         *
         * @return the repair, in fixed words and line numbers
         */
        public String repair() {
            return repair;
        }
    }

    /** One line of the body with the ending it has, empty for a last line without one. */
    private record Line(String text, String end) {

        private boolean blank() {
            return text.isBlank();
        }
    }

    private static final java.util.regex.Pattern ONLY_HASHES =
            java.util.regex.Pattern.compile("#*");

    private static final java.util.regex.Pattern CLOSING_HASHES =
            java.util.regex.Pattern.compile("[ \t]+#+$");

    /** The body's lines, in order. */
    private final List<Line> lines;

    /** The line ending a written line takes: the body's first one. */
    private final String eol;

    /** Whether each line stands in a code block, a fence that opens it or one that closes it. */
    private final boolean[] code;

    /**
     * Whether each line opens a Setext heading as GitHub reads one: the paragraph above an
     * underline.
     */
    private final boolean[] setextStart;

    private BodySections(final List<Line> lines) {
        this.lines = List.copyOf(lines);
        this.code = code(this.lines);
        this.setextStart = setextStarts(this.lines, this.code);
        this.eol =
                lines.stream()
                        .map(Line::end)
                        .filter(end -> !end.isEmpty())
                        .findFirst()
                        .orElse("\n");
    }

    /**
     * Reads a body.
     *
     * @param body the issue's body as the tracker holds it
     * @return its parts
     * @throws IllegalArgumentException when the body is longer than the planner takes
     */
    public static BodySections read(final String body) {
        bounded(body);
        final BodySections known = READ.get(body);
        if (known != null) {
            return known;
        }
        final BodySections read = parsed(body);
        if (READ.size() >= MOST_HELD) {
            READ.clear();
        }
        READ.put(body, read);
        return read;
    }

    /**
     * The bodies read last, by their text: a body is immutable, and a board read again maps the
     * same bodies, so each is parsed once while it stands.
     */
    private static final java.util.Map<String, BodySections> READ =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** How many bodies {@link #READ} holds before it starts again, about four boards' worth. */
    private static final int MOST_HELD = 10_000;

    /** What {@link #ambiguity()} answered, once asked. */
    private volatile @Nullable Optional<String> ambiguity;

    private static BodySections parsed(final String body) {
        final List<Line> lines = new ArrayList<>();
        int at = 0;
        while (at < body.length()) {
            final int feed = body.indexOf('\n', at);
            if (feed < 0) {
                lines.add(new Line(body.substring(at), ""));
                break;
            }
            final boolean cr = feed > at && body.charAt(feed - 1) == '\r';
            lines.add(new Line(body.substring(at, cr ? feed - 1 : feed), cr ? "\r\n" : "\n"));
            at = feed + 1;
        }
        return new BodySections(lines);
    }

    /**
     * Applies a person's edit to a body: original loose paragraphs, named parts, own sections and
     * the entry of one attachment; every byte outside them stays.
     *
     * @param id the item's id, named in a refusal
     * @param held the body as the store holds it
     * @param edit the parts to remove and write
     * @return the new body
     * @throws TextEdit.Refused naming the part, fault and bounded offending line when it cannot be
     *     written as asked
     */
    public static String edited(final String id, final String held, final TextEdit edit) {
        return edited(id, held, edit, OWN);
    }

    /**
     * Applies a person's edit to a body as {@link #edited(String, String, TextEdit)} does, for a
     * tracker that takes no longer one than given.
     *
     * @param id the item's id, named in a refusal
     * @param held the body as the store holds it
     * @param edit the parts to remove and write
     * @param most the longest body the tracker takes
     * @return the new body
     * @throws TextEdit.Refused naming the part, fault and bounded offending line when it cannot be
     *     written as asked; for a body grown too long, the part it grew over the bound with
     */
    public static String edited(
            final String id, final String held, final TextEdit edit, final Takes.Most most) {
        String named = "";
        String over = null;
        try {
            BodySections body = read(held);
            if (!edit.written().isEmpty()
                    || !edit.removed().isEmpty()
                    || !edit.sections().isEmpty()
                    || !edit.paragraphs().isEmpty()
                    || edit.attachment() != null
                    || !edit.answered().isEmpty()) {
                body.unambiguous();
            }
            for (final TextEdit.Section section : edit.sections()) {
                named = section.heading();
                body.checkOwnSection(section.heading(), section.as());
            }
            if (!edit.paragraphs().isEmpty()) {
                named = "paragraphs";
                body = body.withLooseParagraphs(edit.paragraphs());
                over = over(over, named, body, most);
            }
            for (final String words : edit.answered()) {
                named = TextEdit.Part.OPEN_QUESTIONS.heading();
                body = body.withoutAnswered(words);
            }
            for (final TextEdit.Part part : TextEdit.Part.values()) {
                if (edit.removed().contains(part)) {
                    named = part.heading();
                    body = body.without(Part.of(part));
                }
            }
            for (final TextEdit.Part part : TextEdit.Part.values()) {
                final String text = edit.written().get(part);
                if (text != null) {
                    named = part.heading();
                    body = body.withEdited(Part.of(part), text);
                    over = over(over, named, body, most);
                }
            }
            for (final TextEdit.Section section : edit.sections()) {
                named = section.heading();
                body = body.withOwnSection(section.heading(), section.text(), section.as());
                over = over(over, named, body, most);
            }
            final AttachmentEdit attachment = edit.attachment();
            if (attachment != null) {
                named = ATTACHMENTS;
                body = body.withAttachment(attachment);
                over = over(over, named, body, most);
            }
            if (over != null) {
                named = over;
                throw new TooLong(most);
            }
            return body.text();
        } catch (final ContentFault e) {
            throw new TextEdit.Refused(id, named, e.fault, e.found, String.valueOf(e.getMessage()));
        } catch (final IllegalArgumentException e) {
            throw new TextEdit.Refused(
                    id,
                    named,
                    e instanceof TooLong ? TextEdit.Fault.LENGTH : TextEdit.Fault.SECTIONS,
                    "",
                    String.valueOf(e.getMessage()));
        }
    }

    /** The part a body grew over the bound with, or null for one within it. */
    private static @Nullable String over(
            final @Nullable String before,
            final String named,
            final BodySections body,
            final Takes.Most most) {
        if (most.holds(body.text())) {
            return null;
        }
        return before == null ? named : before;
    }

    /** Keeps the fault where it is detected, before the edit supplies its part's real name. */
    private static final class ContentFault extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        private final TextEdit.Fault fault;

        private final String found;

        private ContentFault(final TextEdit.Fault fault, final String found, final String reason) {
            super(reason);
            this.fault = fault;
            this.found = found;
        }
    }

    /**
     * Answers the body as it now stands.
     *
     * @return the body's text
     */
    public String text() {
        final StringBuilder text = new StringBuilder();
        lines.forEach(line -> text.append(line.text()).append(line.end()));
        return text.toString();
    }

    /**
     * Reads a part.
     *
     * @param part the part
     * @return its text without its lead or heading, with line feeds and without the blank lines
     *     around it, or empty when the body has no such part
     */
    public Optional<String> part(final Part part) {
        if (part.leading()) {
            final int[] span = paragraph(part);
            if (span.length == 0) {
                return part == Part.WHAT_MUST_BE_TRUE
                        ? section(WHAT_MUST_BE_TRUE_SECTION)
                        : Optional.empty();
            }
            String text = joined(span[0], span[1]);
            if (part != Part.COVERS) {
                text = text.substring(part.label().length());
            }
            return Optional.of(text.strip());
        }
        return section(part.label());
    }

    /**
     * Reads a second-level section by its name, such as {@code Also needs}.
     *
     * @param name the heading's text after {@code ## }
     * @return its text with line feeds and without the blank lines around it, or empty when the
     *     body has no such section; the first of two with one name
     */
    public Optional<String> section(final String name) {
        final int heading = heading(name);
        if (heading < 0) {
            return Optional.empty();
        }
        return Optional.of(joined(heading + 1, sectionEnd(heading)).strip());
    }

    /**
     * Writes a part: replaces its text, or adds it where the skeleton puts it.
     *
     * @param part the part
     * @param text its new text, without its lead or heading
     * @return the body with the part written
     * @throws Ambiguous when the body's sections cannot be told apart for certain
     * @throws IllegalArgumentException when the text is blank, would open a part of its own, would
     *     leave the body's sections unclear, or the body would grow longer than the planner takes
     */
    public BodySections with(final Part part, final String text) {
        unambiguous();
        final List<String> content = content(part, text);
        final List<Line> out = new ArrayList<>(lines);
        if (part.leading()) {
            if (part != Part.COVERS) {
                content.set(0, part.label() + " " + content.get(0));
            }
            final int[] span = paragraph(part);
            if (span.length == 0) {
                insert(out, leadingPlace(part), content);
            } else {
                final String end = out.get(span[1] - 1).end();
                final List<Line> paragraph = new ArrayList<>(numbered(content, eol));
                paragraph.set(paragraph.size() - 1, new Line(paragraph.getLast().text(), end));
                out.subList(span[0], span[1]).clear();
                out.addAll(span[0], paragraph);
            }
            return checked(out);
        }
        return withSection(part.label(), content, sectionPlace(part));
    }

    /**
     * Writes a second-level section: replaces its text, or adds it at a place.
     *
     * @param label its heading's name
     * @param content its lines, checked
     * @param place where it goes when the body has none
     */
    private BodySections withSection(
            final String label, final List<String> content, final int place) {
        final List<Line> out = new ArrayList<>(lines);
        final int heading = heading(label);
        if (heading < 0) {
            final List<String> section = new ArrayList<>();
            section.add("## " + label);
            section.add("");
            section.addAll(content);
            insert(out, place, section);
        } else {
            final int end = sectionEnd(heading);
            final boolean last = end == out.size();
            // The body's last line keeps its ending, a missing one too.
            final String lastEnd = out.get(end - 1).end();
            final List<String> body = new ArrayList<>();
            body.add("");
            body.addAll(content);
            if (end < out.size()) {
                body.add("");
            }
            out.set(heading, new Line(out.get(heading).text(), eol));
            out.subList(heading + 1, end).clear();
            final List<Line> written = new ArrayList<>(numbered(body, eol));
            if (last) {
                written.set(written.size() - 1, new Line(written.getLast().text(), lastEnd));
            }
            out.addAll(heading + 1, written);
        }
        return checked(out);
    }

    /**
     * Writes what must be true: as the lead's paragraph when it is one paragraph the lead holds,
     * else as a section of its own above every other section, where a body that has that section
     * keeps it.
     *
     * @param text its text
     * @return the body with it written
     * @throws Ambiguous when the body's sections cannot be told apart for certain
     * @throws IllegalArgumentException when even a section cannot hold the text, or the body would
     *     grow longer than the planner takes
     */
    public BodySections withWhatMustBeTrue(final String text) {
        unambiguous();
        if (heading(WHAT_MUST_BE_TRUE_SECTION) < 0) {
            try {
                return with(Part.WHAT_MUST_BE_TRUE, text);
            } catch (final Ambiguous e) {
                throw e;
            } catch (final IllegalArgumentException e) {
                // A text the lead cannot hold goes into a section, unless a lead stands already.
                if (paragraph(Part.WHAT_MUST_BE_TRUE).length > 0) {
                    throw e;
                }
            }
        }
        return withSection(WHAT_MUST_BE_TRUE_SECTION, content(Part.PLAN, text), firstHeading());
    }

    /**
     * Removes a part with its lead or heading.
     *
     * @param part the part
     * @return the body without it, or as it was when it has none
     * @throws Ambiguous when the body's sections cannot be told apart for certain
     * @throws IllegalArgumentException when its removal would leave the body's sections unclear
     */
    public BodySections without(final Part part) {
        unambiguous();
        final List<Line> out = new ArrayList<>(lines);
        if (part.leading()) {
            final int[] span = paragraph(part);
            if (span.length == 0) {
                return this;
            }
            int start = span[0];
            int end = span[1];
            // The blank line that parted it from the next goes with it; a last one takes the
            // blank line above it, and the line before keeps the ending the body had.
            if (end < out.size() && out.get(end).blank()) {
                end++;
            } else if (end == out.size() && start > 0 && out.get(start - 1).blank()) {
                start--;
            }
            final String lastEnd = out.get(end - 1).end();
            out.subList(start, end).clear();
            if (end == lines.size() && start > 0) {
                out.set(start - 1, new Line(out.get(start - 1).text(), lastEnd));
            }
        } else {
            return withoutSection(part.label());
        }
        return checked(out);
    }

    /** The headings of the named parts, which a section of the person's own may not take. */
    private static final java.util.Set<String> RESERVED =
            java.util.Set.of(
                    WHAT_MUST_BE_TRUE_SECTION,
                    "Why this size",
                    "What a user gains",
                    "The test",
                    "Plan",
                    "Acceptance",
                    "Open questions",
                    "To be checked",
                    "Findings",
                    ATTACHMENTS,
                    IssueMapping.ALSO_NEEDS);

    /**
     * Writes or removes a section under a heading of the person's own: its text is replaced, or the
     * section added after the body's last line; null removes it with its heading. Every other byte
     * stays.
     *
     * @param heading the heading's text after {@code ## }
     * @param text its new text, or null to remove the section
     * @param as its new heading, or null to keep the heading
     * @return the body with the section written or removed
     * @throws ContentFault when the heading is one of a part's, or the text would open a section of
     *     its own
     * @throws IllegalArgumentException when the heading stands twice, or the body would grow longer
     *     than the planner takes
     */
    private BodySections withOwnSection(
            final String heading, final @Nullable String text, final @Nullable String as) {
        checkOwnSection(heading, as);
        if (text == null) {
            return withoutSection(heading);
        }
        final int at = heading(heading);
        final BodySections written = withSection(heading, content(Part.PLAN, text), lines.size());
        if (at < 0) {
            return written;
        }
        final List<Line> out = new ArrayList<>(written.lines);
        final Line old = lines.get(at);
        // The heading's own ending stays even in a body with mixed line endings.
        out.set(
                at,
                new Line(
                        as == null ? old.text() : "## " + as,
                        old.end().isEmpty() ? eol : old.end()));
        return checked(out);
    }

    /** Refuses ambiguous sources and rename destinations before any part of the edit is applied. */
    private void checkOwnSection(final String heading, final @Nullable String as) {
        if (RESERVED.contains(heading) || as != null && RESERVED.contains(as)) {
            throw new ContentFault(
                    TextEdit.Fault.HEADING,
                    "",
                    "The heading is one of a part's; write the part under its own name");
        }
        final List<Integer> stands = stands(heading);
        if (stands.size() > 1) {
            throw new IllegalArgumentException(repeated(stands));
        }
        if (as != null) {
            if (stands.isEmpty()) {
                throw new IllegalArgumentException("The section to rename was not found");
            }
            for (int at = 0; at < lines.size(); at++) {
                final Shape shape = code[at] ? null : shape(lines.get(at).text());
                if (shape != null && as.equals(shape.name()) || as.equals(setextName(at))) {
                    throw new IllegalArgumentException(
                            "The new heading already stands in line " + (at + 1));
                }
            }
        }
    }

    /** The numbers of the lines a second-level heading stands in, outside code blocks. */
    private List<Integer> stands(final String heading) {
        final List<Integer> stands = new ArrayList<>();
        for (int at = 0; at < lines.size(); at++) {
            if (!code[at] && heading.equals(headingName(lines.get(at).text()))) {
                stands.add(at + 1);
            }
        }
        return stands;
    }

    private static String repeated(final List<Integer> stands) {
        return "The heading stands more than once, in lines "
                + stands.subList(0, stands.size() - 1).stream()
                        .map(String::valueOf)
                        .collect(java.util.stream.Collectors.joining(", "))
                + " and "
                + stands.getLast();
    }

    /** The links of the body outside code and comments, in its order. */
    List<AttachmentLinks.Link> links() {
        return AttachmentLinks.links(lines.stream().map(Line::text).toList(), code);
    }

    /**
     * The lines under the heading Attachments, {@code [start, end)}: under the first one where it
     * is repeated, and none without it.
     */
    int[] attachmentLines() {
        final int heading = heading(ATTACHMENTS);
        return heading < 0 ? new int[2] : new int[] {heading + 1, sectionEnd(heading)};
    }

    /**
     * Adds or takes out one entry of the section Attachments. It is told by what the section holds
     * whether the change stands already, so one sent again changes nothing.
     *
     * @param edit the change
     * @return the body with it, or as it was when the change stands already
     * @throws ContentFault when the heading stands twice, or what is to be added is not one entry
     */
    private BodySections withAttachment(final AttachmentEdit edit) {
        final List<Integer> stands = stands(ATTACHMENTS);
        if (stands.size() > 1) {
            throw new ContentFault(TextEdit.Fault.SECTIONS, "", repeated(stands));
        }
        final int[] section = attachmentLines();
        final List<AttachmentLinks.Link> held =
                links().stream()
                        .filter(link -> link.at() >= section[0] && link.at() < section[1])
                        .toList();
        return switch (edit) {
            case AttachmentEdit.Add add ->
                    held.stream().anyMatch(link -> link.address().equals(add.address()))
                            ? this
                            : withEntry(add);
            case AttachmentEdit.Remove remove -> {
                final List<AttachmentLinks.Link> equal =
                        held.stream()
                                .filter(link -> link.whole() && link.entry().equals(remove.entry()))
                                .toList();
                yield equal.size() <= remove.left()
                        ? this
                        : withoutEntries(equal.subList(remove.left(), equal.size()));
            }
        };
    }

    private BodySections withEntry(final AttachmentEdit.Add add) {
        final List<String> content = content(Part.PLAN, add.entry());
        final List<AttachmentLinks.Link> links =
                AttachmentLinks.links(content, new boolean[content.size()]);
        if (links.size() != 1
                || !links.getFirst().whole()
                || links.getFirst().first() != 0
                || links.getFirst().at() != content.size() - 1
                || !links.getFirst().address().equals(add.address())) {
            throw new ContentFault(
                    TextEdit.Fault.SECTIONS, "", "The attachment's entry is not one link of it");
        }
        final int heading = heading(ATTACHMENTS);
        if (heading < 0) {
            return withSection(ATTACHMENTS, content, lines.size());
        }
        int last = sectionEnd(heading) - 1;
        while (last > heading && lines.get(last).blank()) {
            last--;
        }
        final int above = last;
        final List<Line> out = new ArrayList<>(lines);
        final boolean unended = out.get(last).end().isEmpty();
        if (unended) {
            out.set(last, new Line(out.get(last).text(), eol));
        }
        final List<Line> added = new ArrayList<>();
        // Right below other text the tracker could read the entry as part of it, such as of HTML.
        if (links().stream().noneMatch(link -> link.whole() && link.at() == above)) {
            added.add(new Line("", eol));
        }
        added.addAll(numbered(content, eol));
        if (unended) {
            added.set(added.size() - 1, new Line(content.getLast(), ""));
        }
        if (last + 1 < out.size() && !out.get(last + 1).blank()) {
            added.add(new Line("", eol));
        }
        out.addAll(last + 1, added);
        return checked(out);
    }

    /** Takes whole entries out, and the section with them once nothing stands in it. */
    private BodySections withoutEntries(final List<AttachmentLinks.Link> entries) {
        final List<Line> out = new ArrayList<>(lines);
        for (final AttachmentLinks.Link entry : entries.reversed()) {
            final boolean unended = out.get(entry.at()).end().isEmpty();
            out.subList(entry.first(), entry.at() + 1).clear();
            if (unended && !out.isEmpty()) {
                out.set(out.size() - 1, new Line(out.getLast().text(), ""));
            }
        }
        final BodySections body = checked(out);
        return body.section(ATTACHMENTS).orElse("").isEmpty()
                ? body.withoutSection(ATTACHMENTS)
                : body;
    }

    /** The whole name of an underlined heading, whose source paragraph may span several lines. */
    private @Nullable String setextName(final int at) {
        if (!setextStart[at]) {
            return null;
        }
        final List<String> name = new ArrayList<>();
        name.add(lines.get(at).text().strip());
        for (int next = at + 1; next < lines.size(); next++) {
            if (setext(lines.get(next - 1).text(), lines.get(next).text())) {
                return String.join(" ", name);
            }
            name.add(lines.get(next).text().strip());
        }
        throw new IllegalStateException("An underlined heading has no underline");
    }

    /**
     * Answers the person's own second-level sections by heading, excluding the named parts and the
     * headings a text edit cannot name, which no edit can address and so leave the rest readable.
     *
     * @return their text, without each heading, in body order
     * @throws IllegalArgumentException when a heading an edit can name stands more than once
     */
    public java.util.Map<String, String> ownSections() {
        final java.util.Map<String, String> own = new java.util.LinkedHashMap<>();
        for (int at = 0; at < lines.size(); at++) {
            final String name = code[at] ? null : headingName(lines.get(at).text());
            if (name != null && !RESERVED.contains(name) && TextEdit.Section.heading(name)) {
                if (own.putIfAbsent(name, joined(at + 1, sectionEnd(at)).strip()) != null) {
                    throw new IllegalArgumentException(
                            "A person's heading stands more than once, in line " + (at + 1));
                }
            }
        }
        return java.util.Collections.unmodifiableMap(own);
    }

    /**
     * Checks a body given whole as strictly as the sections it is made of: no heading but its
     * second-level ones opens a part, nothing is left open, and no section stands twice.
     *
     * @throws IllegalArgumentException naming what does not hold
     */
    void checkWhole() {
        unambiguous();
        ownSections();
        final StringBuilder rest = new StringBuilder();
        for (int at = 0; at < lines.size(); at++) {
            final String text = lines.get(at).text();
            rest.append(code[at] || headingName(text) == null ? text : "").append('\n');
        }
        content(Part.PLAN, rest.toString());
    }

    /**
     * Answers the loose paragraphs above the first section, excluding covers and named leads.
     *
     * @return each whole paragraph in body order, without its final line ending
     */
    public List<String> looseParagraphs() {
        return looseSpans().stream().map(this::paragraphText).toList();
    }

    /**
     * The loose paragraphs' spans in the original body, so a replacement cannot become a target.
     */
    private List<int[]> looseSpans() {
        final List<int[]> all = paragraphs();
        return all.stream()
                .skip(1)
                .filter(span -> lead(lines.get(span[0]).text()) == null)
                .toList();
    }

    /** A paragraph's exact text, keeping every ending except the last line's. */
    private String paragraphText(final int[] span) {
        final StringBuilder text = new StringBuilder();
        for (int at = span[0]; at < span[1]; at++) {
            final Line line = lines.get(at);
            text.append(line.text());
            if (at + 1 < span[1]) {
                text.append(line.end());
            }
        }
        return text.toString();
    }

    /**
     * Rewrites or removes one loose paragraph identified by its exact text as read.
     *
     * @param text the whole original paragraph, without its final line ending
     * @param now one replacement paragraph, or null to remove it with a separating blank line
     * @return the changed body, with every other byte kept
     * @throws IllegalArgumentException when the target is missing or repeated, or the new text
     *     would open a heading, lead or another paragraph
     */
    public BodySections withLooseParagraph(final String text, final @Nullable String now) {
        return withLooseParagraphs(List.of(new TextEdit.Paragraph(text, now)));
    }

    /** A resolved paragraph edit, whose replacement is checked before the body changes. */
    private record ParagraphChange(int[] span, @Nullable List<String> content) {}

    /**
     * Resolves every paragraph against the body read and applies them from the last span upward.
     */
    private BodySections withLooseParagraphs(final List<TextEdit.Paragraph> paragraphs) {
        unambiguous();
        final java.util.Map<String, List<int[]>> loose = new java.util.HashMap<>();
        for (final int[] span : looseSpans()) {
            loose.computeIfAbsent(paragraphText(span), ignored -> new ArrayList<>()).add(span);
        }
        final List<ParagraphChange> changes = new ArrayList<>();
        int entry = 0;
        for (final TextEdit.Paragraph paragraph : paragraphs) {
            entry++;
            final List<int[]> found = loose.getOrDefault(paragraph.text(), List.of());
            if (found.isEmpty()) {
                throw new IllegalArgumentException(
                        "The loose paragraph named in entry " + entry + " was not found");
            }
            if (found.size() > 1) {
                throw new IllegalArgumentException(
                        "The loose paragraph named in entry "
                                + entry
                                + " stands more than once, in lines "
                                + found.stream()
                                        .map(span -> String.valueOf(span[0] + 1))
                                        .collect(java.util.stream.Collectors.joining(", ")));
            }
            final String now = paragraph.now();
            final List<String> replacement = now == null ? null : looseContent(now);
            if (!paragraph.text().equals(now)) {
                changes.add(new ParagraphChange(found.getFirst(), replacement));
            }
        }
        changes.sort(
                java.util.Comparator.comparingInt((ParagraphChange change) -> change.span()[0])
                        .reversed());
        final List<Line> out = new ArrayList<>(lines);
        for (final ParagraphChange change : changes) {
            int start = change.span()[0];
            int end = change.span()[1];
            final List<String> replacement = change.content();
            if (replacement == null) {
                if (end < out.size() && out.get(end).blank()) {
                    end++;
                } else if (end == out.size() && start > 0 && out.get(start - 1).blank()) {
                    start--;
                }
                out.subList(start, end).clear();
            } else {
                final String lastEnd = out.get(end - 1).end();
                final List<Line> written = new ArrayList<>(numbered(replacement, eol));
                written.set(written.size() - 1, new Line(written.getLast().text(), lastEnd));
                out.subList(start, end).clear();
                out.addAll(start, written);
            }
        }
        return checked(out);
    }

    /**
     * Keeps a loose replacement a paragraph even when a lower-level heading would not split the
     * body.
     */
    private static List<String> looseContent(final String text) {
        final List<String> content = content(Part.COVERS, text);
        final Fence fence = new Fence();
        for (final String line : content) {
            if (!fence.inside(line) && shape(line) != null) {
                throw new ContentFault(
                        TextEdit.Fault.HEADING, line, "A loose paragraph holds a heading");
            }
        }
        return content;
    }

    /**
     * Whether words stand under Open questions as one whole entry, a list entry with all under it
     * or a paragraph; only blanks and the entry's list mark may differ.
     *
     * @param words the words
     * @return true where they do
     */
    public boolean standsOpen(final String words) {
        final String asked = plain(words);
        return openEntries().stream().anyMatch(entry -> entry.words().equals(asked));
    }

    /**
     * Whether an answered entry can be taken out for certain: its words stand under Open questions
     * as one whole entry, and nowhere else there.
     *
     * @param words the entry's words
     * @return true where it can
     */
    public boolean takesAnswered(final String words) {
        final String asked = plain(words);
        if (asked.isEmpty() || !standsOpen(words)) {
            return false;
        }
        int stands = 0;
        for (final Entry entry : openEntries()) {
            for (int at = entry.words().indexOf(asked);
                    at >= 0;
                    at = entry.words().indexOf(asked, at + 1)) {
                stands++;
            }
        }
        return stands == 1;
    }

    /**
     * Takes an answered entry out with the blank lines that parted it from the next, and the
     * section with its last entry. Every other byte stays; an entry that cannot be told stays too.
     */
    private BodySections withoutAnswered(final String words) {
        if (!takesAnswered(words)) {
            return this;
        }
        final String asked = plain(words);
        final Entry entry =
                openEntries().stream()
                        .filter(each -> each.words().equals(asked))
                        .findFirst()
                        .orElseThrow();
        final int heading = heading(Part.OPEN_QUESTIONS.label());
        final int section = sectionEnd(heading);
        int from = entry.from();
        int to = entry.to();
        final boolean apart = from - 1 == heading || lines.get(from - 1).blank();
        while (apart && to < section && lines.get(to).blank()) {
            to++;
        }
        while (to == lines.size() && from - 1 > heading && lines.get(from - 1).blank()) {
            from--;
        }
        final List<Line> out = new ArrayList<>(lines);
        out.subList(from, to).clear();
        final BodySections body = checked(out);
        return body.section(Part.OPEN_QUESTIONS.label()).orElse("").isEmpty()
                ? body.withoutSection(Part.OPEN_QUESTIONS.label())
                : body;
    }

    /** One entry of Open questions: its lines {@code [from, to)} and its words. */
    private record Entry(int from, int to, String words) {}

    /** The mark that opens a list entry. */
    private static final java.util.regex.Pattern MARK =
            java.util.regex.Pattern.compile("\\s*(?:[-*+]|[0-9]{1,9}[.)])(?:\\s+|$)");

    /** An entry's words without its list mark, every run of blanks as one. */
    private static String plain(final String text) {
        final java.util.regex.Matcher mark = MARK.matcher(text);
        return (mark.lookingAt() ? text.substring(mark.end()) : text)
                .replaceAll("\\s+", " ")
                .strip();
    }

    /**
     * The entries of Open questions: each list entry of the first level with all that stands under
     * it, and each paragraph or code block beside them. A lower heading is none.
     */
    private List<Entry> openEntries() {
        final int heading = heading(Part.OPEN_QUESTIONS.label());
        if (heading < 0) {
            return List.of();
        }
        final List<Entry> entries = new ArrayList<>();
        final int end = sectionEnd(heading);
        int from = -1;
        int last = heading;
        for (int at = heading + 1; at < end; at++) {
            final String text = lines.get(at).text();
            if (!code[at] && text.isBlank()) {
                continue;
            }
            if (from < 0 || opens(at, from, last)) {
                if (from >= 0) {
                    entries.add(entry(from, last + 1));
                }
                from = !code[at] && shape(text) != null ? -1 : at;
            }
            last = at;
        }
        if (from >= 0) {
            entries.add(entry(from, last + 1));
        }
        return entries;
    }

    private Entry entry(final int from, final int to) {
        return new Entry(from, to, plain(joined(from, to)));
    }

    /** Whether a line opens an entry of its own behind the one its last line so far is given of. */
    private boolean opens(final int at, final int from, final int last) {
        if (code[at] && code[at - 1]) {
            return false;
        }
        final String text = lines.get(at).text();
        final boolean list = !code[from] && MARK.matcher(lines.get(from).text()).lookingAt();
        if (list && Fence.indent(text) >= Fence.indent(lines.get(from).text()) + 2) {
            return false;
        }
        return at > last + 1
                || !code[at] && (shape(text) != null || MARK.matcher(text).lookingAt());
    }

    /** Removes a second-level section with its heading, or answers the body when it has none. */
    private BodySections withoutSection(final String label) {
        final List<Line> out = new ArrayList<>(lines);
        final int heading = heading(label);
        if (heading < 0) {
            return this;
        }
        final int end = sectionEnd(heading);
        // A last section takes the blank line above it, so the body ends as the one before.
        final int start =
                end == out.size() && heading > 0 && out.get(heading - 1).blank()
                        ? heading - 1
                        : heading;
        out.subList(start, end).clear();
        return checked(out);
    }

    /**
     * Writes a part an edit names: what must be true in the form its text needs, the lead's
     * paragraph for one paragraph the lead holds, else its section above every other section, the
     * other form taken out; any other part as {@link #with(Part, String)} writes it.
     *
     * @param part the part
     * @param text its new text
     * @return the body with the part written
     * @throws Ambiguous when the body's sections cannot be told apart for certain
     * @throws IllegalArgumentException when neither form can hold the text, or the body would grow
     *     longer than the planner takes
     */
    public BodySections withEdited(final Part part, final String text) {
        if (part != Part.WHAT_MUST_BE_TRUE) {
            return with(part, text);
        }
        unambiguous();
        try {
            return withoutSection(WHAT_MUST_BE_TRUE_SECTION).with(part, text);
        } catch (final Ambiguous e) {
            throw e;
        } catch (final IllegalArgumentException e) {
            // A text the lead cannot hold goes into the section.
        }
        final BodySections body = without(part);
        return body.withSection(
                WHAT_MUST_BE_TRUE_SECTION, content(Part.PLAN, text), body.firstHeading());
    }

    /**
     * Tells whether the body splits into sections unambiguously, as a write needs: every code block
     * closes; none runs over a heading-shaped line and a fence of its own kind at least as long
     * (the sign of a fence left open by hand that pairs with a later block's); none opened under a
     * section of the skeleton holds a line shaped as the heading of one; none opened above the
     * first section holds a heading-shaped line or a lead; every HTML comment, pre and details
     * block closes and holds no heading-shaped line; every line Markdown reads as a heading of the
     * first or second level is written as two hashes, a space and a name; no section of the
     * skeleton stands twice; and no leading paragraph stands twice. A read takes the body either
     * way.
     *
     * @return the first thing a person must repair, in fixed words and line numbers, or empty when
     *     the body can be written
     */
    public Optional<String> ambiguity() {
        final Optional<String> known = ambiguity;
        if (known != null) {
            return known;
        }
        final Optional<String> found = ambiguityFound();
        ambiguity = found;
        return found;
    }

    private Optional<String> ambiguityFound() {
        final Optional<String> fences = fences();
        if (fences.isPresent()) {
            return fences;
        }
        for (final Html kind : HTML) {
            final Optional<String> html = html(kind);
            if (html.isPresent()) {
                return html;
            }
        }
        for (int at = 0; at < lines.size(); at++) {
            final Shape shape = code[at] ? null : shape(lines.get(at).text());
            if (shape != null && shape.level() <= 2 && !written(lines.get(at).text(), shape)) {
                return Optional.of(
                        "the heading in line "
                                + (at + 1)
                                + " is not written as two hashes, a space and a name, so whether"
                                + " it opens a section is unclear");
            }
        }
        final java.util.Map<String, Integer> headings = new java.util.HashMap<>();
        for (int at = 0; at < lines.size(); at++) {
            final String name = code[at] ? null : headingName(lines.get(at).text());
            // A person's own headings may repeat: the planner never writes under them.
            if (name == null || !known(name)) {
                continue;
            }
            final Integer first = headings.putIfAbsent(name, at);
            if (first != null) {
                return Optional.of(
                        "the section "
                                + name
                                + " in line "
                                + (at + 1)
                                + " repeats the one in line "
                                + (first + 1));
            }
        }
        final java.util.Set<Part> leads = java.util.EnumSet.noneOf(Part.class);
        for (final int[] span : paragraphs()) {
            final Part lead = lead(lines.get(span[0]).text());
            if (lead != null && !leads.add(lead)) {
                return Optional.of(
                        "the paragraph "
                                + lead.named()
                                + " in line "
                                + (span[0] + 1)
                                + " stands twice");
            }
        }
        final int[] lead = paragraph(Part.WHAT_MUST_BE_TRUE);
        final int section = heading(WHAT_MUST_BE_TRUE_SECTION);
        if (lead.length > 0 && section >= 0) {
            return Optional.of(
                    "What must be true stands as the paragraph in line "
                            + (lead[0] + 1)
                            + " and as the section in line "
                            + (section + 1));
        }
        return Optional.empty();
    }

    /** The first fault of the body's code blocks, or empty. */
    private Optional<String> fences() {
        final Fence fence = new Fence();
        int opened = -1;
        boolean heading = false;
        boolean section = false;
        boolean inner = false;
        boolean leads = false;
        for (int at = 0; at < lines.size(); at++) {
            final String text = lines.get(at).text();
            if (opened < 0) {
                if (fence.inside(text)) {
                    opened = at;
                    heading = false;
                    section = false;
                    inner = false;
                    leads = false;
                }
                continue;
            }
            final boolean sign = fence.ofItsKind(text);
            fence.inside(text);
            if (!fence.open()) {
                final String under = sectionAbove(opened);
                if (under == null && (heading || leads)) {
                    // Above the first section the leading paragraphs are the skeleton's too.
                    return Optional.of(
                            "the code block opened in "
                                    + place(opened)
                                    + " above the first section holds a heading-shaped line or a"
                                    + " lead, so where it closes is unclear");
                }
                if (section && under != null && known(under)) {
                    return Optional.of(
                            "the code block opened in "
                                    + place(opened)
                                    + " holds a line shaped as the heading of a section, so where"
                                    + " it closes is unclear");
                }
                if (heading && inner) {
                    return Optional.of(
                            "the code block opened in "
                                    + place(opened)
                                    + " runs over a heading and a fence of its own, so where it"
                                    + " closes is unclear");
                }
                opened = -1;
            } else {
                final Shape shape = shape(text);
                heading |= shape != null && shape.level() <= 2;
                section |= shape != null && shape.level() <= 2 && known(shape.name());
                inner |= sign;
                leads |= lead(text) != null;
            }
        }
        if (opened >= 0) {
            return Optional.of(
                    "the code block opened in " + place(stray(opened)) + " never closes");
        }
        return Optional.empty();
    }

    /**
     * The fence a person most likely left open: the first opening fence without which every block
     * closes and none runs over a second-level heading, else the one that never closes.
     */
    private int stray(final int unclosed) {
        final Fence fence = new Fence();
        for (int at = 0; at < lines.size(); at++) {
            final boolean was = fence.open();
            fence.inside(lines.get(at).text());
            if (!was && fence.open() && sound(at)) {
                return at;
            }
        }
        return unclosed;
    }

    /** Whether every code block closes and none holds a second-level heading, one line left out. */
    private boolean sound(final int skip) {
        final Fence fence = new Fence();
        boolean open = false;
        for (int at = 0; at < lines.size(); at++) {
            if (at == skip) {
                continue;
            }
            final String text = lines.get(at).text();
            fence.inside(text);
            if (open && fence.open()) {
                final Shape shape = shape(text);
                if (shape != null && shape.level() == 2) {
                    return false;
                }
            }
            open = fence.open();
        }
        return !open;
    }

    /** The first fault of one kind of HTML block, or empty. */
    private Optional<String> html(final Html kind) {
        return htmlFault(kind).map(HtmlFault::repair);
    }

    /** A fault of an HTML block: what to repair and the number of the line that opened it. */
    private record HtmlFault(String repair, int line) {}

    private Optional<HtmlFault> htmlFault(final Html kind) {
        int depth = 0;
        int opened = -1;
        for (int at = 0; at < lines.size(); at++) {
            if (code[at]) {
                continue;
            }
            final String text = lines.get(at).text();
            final Shape shape = shape(text);
            if (depth > 0 && shape != null && shape.level() <= 2) {
                return Optional.of(
                        new HtmlFault(
                                "the "
                                        + kind.named()
                                        + " opened in "
                                        + place(opened)
                                        + " holds a heading-shaped line, so where its section ends"
                                        + " is unclear",
                                opened));
            }
            int from = 0;
            while (true) {
                // Comments and pre blocks keep backticks literal until they close.
                final String prose =
                        depth == 0 || kind.nests() ? outsideCodeSpans(text, from) : text;
                final java.util.regex.Matcher open = kind.opener().matcher(prose);
                final java.util.regex.Matcher close = kind.closer().matcher(text);
                final boolean opens = (depth == 0 || kind.nests()) && open.find(from);
                final boolean closes = depth > 0 && close.find(from);
                if (opens && (!closes || open.start() < close.start())) {
                    if (depth == 0) {
                        opened = at;
                    }
                    depth++;
                    from = open.end();
                } else if (closes) {
                    depth--;
                    from = close.end();
                } else {
                    break;
                }
            }
        }
        if (depth > 0) {
            return Optional.of(
                    new HtmlFault(
                            "the " + kind.named() + " opened in " + place(opened) + " never closes",
                            opened));
        }
        return Optional.empty();
    }

    /** Masks matched backtick spans so their HTML examples cannot open a block. */
    private static String outsideCodeSpans(final String text, final int from) {
        final StringBuilder prose = new StringBuilder(text);
        int at = from;
        while (at < text.length()) {
            if (text.charAt(at) == '\\') {
                at += 2;
                continue;
            }
            if (text.charAt(at) != '`') {
                at++;
                continue;
            }
            final int end = backticksEnd(text, at);
            final int length = end - at;
            int close = end;
            boolean matched = false;
            while (close < text.length()) {
                if (text.charAt(close) != '`') {
                    close++;
                    continue;
                }
                final int after = backticksEnd(text, close);
                if (after - close == length) {
                    for (int mask = at; mask < after; mask++) {
                        prose.setCharAt(mask, ' ');
                    }
                    at = after;
                    matched = true;
                    break;
                }
                close = after;
            }
            if (!matched) {
                at = end;
            }
        }
        return prose.toString();
    }

    /** The end of one complete backtick run; only an equally long run closes a code span. */
    private static int backticksEnd(final String text, final int start) {
        int end = start;
        while (end < text.length() && text.charAt(end) == '`') {
            end++;
        }
        return end;
    }

    /**
     * A kind of HTML block Markdown passes through as it stands, so a heading-shaped line in it is
     * no section for GitHub while the planner could read one.
     *
     * @param named how a repair names it
     * @param opener what opens it
     * @param closer what closes it
     * @param nests whether one opens inside another
     */
    private record Html(
            String named,
            java.util.regex.Pattern opener,
            java.util.regex.Pattern closer,
            boolean nests) {}

    private static final List<Html> HTML =
            List.of(
                    new Html(
                            "HTML comment",
                            java.util.regex.Pattern.compile("<!--"),
                            java.util.regex.Pattern.compile("-->"),
                            false),
                    new Html(
                            "pre block",
                            java.util.regex.Pattern.compile("(?i)<pre(?=[\\s>]|$)"),
                            java.util.regex.Pattern.compile("(?i)</pre\\s*>"),
                            false),
                    new Html(
                            "details block",
                            java.util.regex.Pattern.compile("(?i)<details(?=[\\s>]|$)"),
                            java.util.regex.Pattern.compile("(?i)</details\\s*>"),
                            true));

    /**
     * A Setext heading's underline: one or more {@code =} or {@code -}, indented by three at most.
     */
    private static final java.util.regex.Pattern UNDERLINE =
            java.util.regex.Pattern.compile("^ {0,3}(=+|-+)[ \\t]*$");

    /** A line that opens a list item, a quote or a table row, which an underline does not head. */
    private static final java.util.regex.Pattern NOT_A_PARAGRAPH =
            java.util.regex.Pattern.compile("^ {0,3}([-*+]|[0-9]{1,9}[.)])([ \\t]|$)|^ {0,3}[>|]");

    /** A raw HTML heading tag, opened. */
    private static final java.util.regex.Pattern HEADING_TAG =
            java.util.regex.Pattern.compile("(?i)<h[1-6](?=[\\s>/]|$)");

    /** The bracket of a heading tag, opened or closed, with a backslash that stands before it. */
    private static final java.util.regex.Pattern ANY_HEADING_TAG =
            java.util.regex.Pattern.compile("(?i)(?:(?<!\\\\)\\\\)?<(?=/?h[1-6](?:[\\s>/]|$))");

    /** A line that opens an HTML block. */
    private static final java.util.regex.Pattern HTML_START =
            java.util.regex.Pattern.compile("^ {0,3}<(/?[A-Za-z]|[!?])");

    /** A line that opens an HTML block closed by its own end tag, past any blank line. */
    private static final java.util.regex.Pattern RAW_BLOCK =
            java.util.regex.Pattern.compile("(?i)^ {0,3}<(script|style|textarea)(?=[\\s>]|$)");

    /**
     * Whether a line underlines the one above as a Setext heading: the line above is a paragraph
     * line, not a heading, a list item, a quote, a table row or a blank line.
     */
    private static boolean setext(final String above, final String underline) {
        return UNDERLINE.matcher(underline).matches()
                && !above.isBlank()
                && shape(above) == null
                && !NOT_A_PARAGRAPH.matcher(above).find()
                && !UNDERLINE.matcher(above).matches();
    }

    private void unambiguous() {
        final Optional<String> repair = ambiguity();
        if (repair.isPresent()) {
            throw new Ambiguous(repair.get());
        }
    }

    /** A line by its number, with the section it stands in when that is one of the skeleton's. */
    private String place(final int at) {
        final String name = sectionAbove(at);
        // A person's own heading is their words, so it is not repeated.
        return "line " + (at + 1) + (name != null && known(name) ? " under " + name : "");
    }

    /** The name of the section a line stands in, or null above the first. */
    private @Nullable String sectionAbove(final int at) {
        for (int heading = at - 1; heading >= 0; heading--) {
            final String name = code[heading] ? null : headingName(lines.get(heading).text());
            if (name != null) {
                return name;
            }
        }
        return null;
    }

    /** Whether a heading's name is a section of the skeleton, safe to repeat in a message. */
    private static boolean known(final String name) {
        if (WHAT_MUST_BE_TRUE_SECTION.equals(name)) {
            return true;
        }
        for (final Part part : Part.values()) {
            if (!part.leading() && part.label().equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes a stage's result into the body: the parts a result of its kind writes, each replacing
     * what stood there, every other part as it was. Its size and an estimate's minutes are fields
     * of the project, not parts of the body.
     *
     * @param kind what the stage handed back
     * @param result the issue's result
     * @return the body with the result
     * @throws IllegalArgumentException as {@link #with(Part, String)}
     */
    public BodySections withResult(final StageResult.Kind kind, final StageResult.ForIssue result) {
        BodySections body = with(Part.WHY_THIS_SIZE, result.sizeWhy());
        final String plan = result.plan();
        if (plan != null) {
            body = body.with(Part.PLAN, plan);
        }
        // Only an analysis says what is still to be checked; an estimate leaves it as it stands.
        if (kind == StageResult.Kind.ANALYSIS) {
            body =
                    result.toBeChecked().isEmpty()
                            ? body.without(Part.TO_BE_CHECKED)
                            : body.with(Part.TO_BE_CHECKED, bullets(result.toBeChecked()));
        }
        if (!result.findings().isEmpty()) {
            body = body.with(Part.FINDINGS, bullets(result.findings()));
        }
        return body;
    }

    /**
     * Adds one finding under the findings, after those that stand; one that stands already as a
     * bullet is not added twice, so a save sent again leaves the body as it is.
     *
     * @param finding the finding, one line
     * @return the body with the finding
     * @throws Ambiguous when the body's sections cannot be told apart for certain
     * @throws IllegalArgumentException as {@link #with(Part, String)} refuses a text
     */
    public BodySections withFinding(final String finding) {
        final String bullet = "- " + finding.strip();
        final String standing = part(Part.FINDINGS).orElse("");
        if (standing.lines().anyMatch(line -> line.strip().equals(bullet))) {
            return this;
        }
        return with(Part.FINDINGS, standing.isEmpty() ? bullet : standing + "\n" + bullet);
    }

    private static String bullets(final List<String> items) {
        final StringBuilder text = new StringBuilder();
        items.forEach(item -> text.append("- ").append(item.strip()).append('\n'));
        return text.toString();
    }

    private static void bounded(final String body) {
        if (body.length() > LONGEST) {
            throw new TooLong(OWN);
        }
    }

    /**
     * A body written from one that could be told apart: refused when it grew past the planner's
     * bound, or when what was written left a block open across its sections, since every later
     * write would then skip it.
     */
    private static BodySections checked(final List<Line> out) {
        final BodySections body = new BodySections(out);
        bounded(body.text());
        final Optional<String> repair = body.ambiguity();
        if (repair.isPresent()) {
            throw new IllegalArgumentException(
                    "A part of the body would leave its sections unclear: " + repair.get());
        }
        return body;
    }

    /**
     * A text an agent wrote, its headings that would open a part of their own written as text: the
     * hashes of the first and second level and the line under an underlined heading with a
     * backslash before them, a heading tag with its bracket as an entity, since a backslash leaves
     * it a tag for {@link #with}. Every word and level stays as written, and a text given again is
     * answered as it is. A heading in a code block or a code span is none.
     *
     * @param text the text
     * @return it with line feeds and without the blank lines around it
     */
    public static String headingsAsText(final String text) {
        final List<String> out = new ArrayList<>();
        final Fence fence = new Fence();
        String above = "";
        for (final String line : text.replace("\r\n", "\n").strip().split("\n", -1)) {
            if (fence.inside(line)) {
                out.add(line);
                above = "";
                continue;
            }
            final String tagless = tagsAsText(line);
            final Shape shape = shape(tagless);
            final int indent = Fence.indent(tagless);
            // Judged under the line above as it is written now: a rule below a heading underlines
            // the text the heading became.
            above =
                    shape != null && shape.level() <= 2 || setext(above, tagless)
                            ? tagless.substring(0, indent) + "\\" + tagless.substring(indent)
                            : tagless;
            out.add(above);
        }
        return String.join("\n", out);
    }

    private static String tagsAsText(final String line) {
        final java.util.regex.Matcher tag = ANY_HEADING_TAG.matcher(outsideCodeSpans(line, 0));
        final StringBuilder text = new StringBuilder();
        int from = 0;
        while (tag.find()) {
            text.append(line, from, tag.start()).append("&lt;");
            from = tag.end();
        }
        return text.append(line, from, line.length()).toString();
    }

    /** The text's lines, refused when blank or when they would open a part of their own. */
    private static List<String> content(final Part part, final String text) {
        final String normalized = text.replace("\r\n", "\n");
        final String lf = normalized.strip();
        if (lf.isEmpty()) {
            throw new ContentFault(
                    TextEdit.Fault.BLANK_LINE,
                    normalized,
                    "A part of the body is blank or breaks lines oddly");
        }
        if (lf.indexOf('\r') >= 0) {
            final String before = normalized.substring(0, normalized.indexOf('\r'));
            throw new ContentFault(
                    TextEdit.Fault.BLANK_LINE,
                    before.substring(before.lastIndexOf('\n') + 1),
                    "A part of the body is blank or breaks lines oddly");
        }
        final List<String> content = new ArrayList<>(List.of(lf.split("\n", -1)));
        final List<String> original = List.of(normalized.split("\n", -1));
        final int skipped =
                (int)
                        normalized
                                .substring(0, normalized.indexOf(lf))
                                .chars()
                                .filter(character -> character == '\n')
                                .count();
        final Fence fence = new Fence();
        String opened = "";
        boolean htmlBlock = false;
        @Nullable String above = null;
        for (int at = 0; at < content.size(); at++) {
            final String line = content.get(at);
            // The line as it will stand: a leading part's first one follows its lead.
            final String standing =
                    at == 0 && part.leading() && part != Part.COVERS
                            ? part.label() + " " + line
                            : line;
            final boolean wasOpen = fence.open();
            final boolean code = fence.inside(standing);
            if (!wasOpen && fence.open()) {
                opened = original.get(skipped + at);
                if (htmlBlock) {
                    // GitHub reads the fence as HTML until the block's blank line, so the lines
                    // it would hide from the check are headings there.
                    throw new ContentFault(
                            TextEdit.Fault.OPEN_BLOCK,
                            original.get(skipped + at),
                            "A part of the body opens a code block inside an HTML block");
                }
            }
            if (code) {
                above = null;
            } else if (standing.isBlank()) {
                htmlBlock = false;
                above = null;
            } else {
                if (above != null && setext(above, standing)) {
                    throw new ContentFault(
                            TextEdit.Fault.HEADING,
                            original.get(skipped + at),
                            "A part of the body holds an underlined heading that would open a"
                                    + " part of its own");
                }
                if (HEADING_TAG.matcher(outsideCodeSpans(standing, 0)).find()) {
                    throw new ContentFault(
                            TextEdit.Fault.HEADING,
                            original.get(skipped + at),
                            "A part of the body holds a heading tag that would open a part of its"
                                    + " own");
                }
                if (RAW_BLOCK.matcher(standing).find()) {
                    throw new ContentFault(
                            TextEdit.Fault.OPEN_BLOCK,
                            original.get(skipped + at),
                            "A part of the body leaves a script, style or textarea block open"
                                    + " or its sections unclear");
                }
                htmlBlock |= HTML_START.matcher(standing).find();
                above = standing;
            }
            final Shape shape = code ? null : shape(standing);
            if (shape != null && shape.level() <= 2
                    || part.leading() && (line.isBlank() || lead(line) != null)) {
                final TextEdit.Fault fault =
                        shape != null && shape.level() <= 2
                                ? TextEdit.Fault.HEADING
                                : line.isBlank() ? TextEdit.Fault.BLANK_LINE : TextEdit.Fault.LEAD;
                final String what =
                        switch (fault) {
                            case HEADING -> "a heading";
                            case LEAD -> "a lead";
                            default -> "a blank line";
                        };
                throw new ContentFault(
                        fault,
                        original.get(skipped + at),
                        "A part of the body holds " + what + " that would open a part of its own");
            }
        }
        if (fence.open()) {
            throw new ContentFault(
                    TextEdit.Fault.CODE_BLOCK,
                    opened,
                    "A part of the body leaves a code block open");
        }
        final BodySections body = read(lf);
        for (final Html kind : HTML) {
            final Optional<HtmlFault> fault = body.htmlFault(kind);
            if (fault.isPresent()) {
                throw new ContentFault(
                        kind.named().equals("HTML comment")
                                ? TextEdit.Fault.HTML_COMMENT
                                : TextEdit.Fault.OPEN_BLOCK,
                        original.get(skipped + fault.get().line()),
                        "A part of the body leaves its "
                                + kind.named()
                                + " open or its sections unclear");
            }
        }
        return content;
    }

    /** The lines, each ending as given. */
    private static List<Line> numbered(final List<String> texts, final String end) {
        return texts.stream().map(text -> new Line(text, end)).toList();
    }

    /** Inserts new lines at an index, parted from what stands before and after by a blank line. */
    private void insert(final List<Line> out, final int at, final List<String> texts) {
        final List<Line> added = new ArrayList<>();
        if (at > 0) {
            final Line before = out.get(at - 1);
            if (before.end().isEmpty()) {
                out.set(at - 1, new Line(before.text(), eol));
            }
            if (!before.blank()) {
                added.add(new Line("", eol));
            }
        }
        added.addAll(numbered(texts, eol));
        if (at < out.size() && !out.get(at).blank()) {
            added.add(new Line("", eol));
        }
        out.addAll(at, added);
    }

    /**
     * Where a missing leading part goes: what it covers first, where it is read back; any other
     * after the last earlier one, else before a later one.
     */
    private int leadingPlace(final Part part) {
        if (part == Part.COVERS) {
            return 0;
        }
        for (int earlier = part.ordinal() - 1; earlier >= 0; earlier--) {
            final int[] span = paragraph(Part.values()[earlier]);
            if (span.length > 0) {
                return span[1];
            }
        }
        for (int later = part.ordinal() + 1; later < Part.PLAN.ordinal(); later++) {
            final int[] span = paragraph(Part.values()[later]);
            if (span.length > 0) {
                return span[0];
            }
        }
        final List<int[]> spans = paragraphs();
        return !spans.isEmpty() && comment(spans.getFirst()) ? spans.getFirst()[0] : firstHeading();
    }

    /** Where a missing section goes: after the last earlier one, else before a later one. */
    private int sectionPlace(final Part part) {
        int at = -1;
        for (int earlier = Part.PLAN.ordinal(); earlier < part.ordinal(); earlier++) {
            final int heading = heading(Part.values()[earlier].label());
            if (heading >= 0) {
                at = Math.max(at, sectionEnd(heading));
            }
        }
        if (at >= 0) {
            return at;
        }
        for (int later = part.ordinal() + 1; later < Part.values().length; later++) {
            final int heading = heading(Part.values()[later].label());
            if (heading >= 0) {
                return heading;
            }
        }
        return lines.size();
    }

    /**
     * The span of a leading part's paragraph, {@code [start, end)}, or none; the covers paragraph
     * is the first one, when it opens with no lead.
     */
    private int[] paragraph(final Part part) {
        final List<int[]> spans = paragraphs();
        for (final int[] span : spans) {
            final Part lead = lead(lines.get(span[0]).text());
            if (part == Part.COVERS
                    ? lead == null && span == spans.getFirst() && !comment(span)
                    : lead == part) {
                return span;
            }
        }
        return new int[0];
    }

    /** Whether a paragraph is only an HTML comment, which belongs to no part. */
    private boolean comment(final int[] span) {
        final StringBuilder text = new StringBuilder();
        for (int at = span[0]; at < span[1]; at++) {
            text.append(lines.get(at).text()).append('\n');
        }
        final String trimmed = text.toString().strip();
        return trimmed.startsWith("<!--") && trimmed.endsWith("-->");
    }

    /**
     * The paragraphs above the first section, each {@code [start, end)}: parted by a blank line or
     * a lead outside code blocks.
     */
    private List<int[]> paragraphs() {
        final int stop = firstHeading();
        final List<int[]> spans = new ArrayList<>();
        int start = -1;
        for (int at = 0; at < stop; at++) {
            final String text = lines.get(at).text();
            final boolean blank = !code[at] && text.isBlank();
            if (start >= 0 && (blank || !code[at] && lead(text) != null)) {
                spans.add(new int[] {start, at});
                start = -1;
            }
            if (start < 0 && !blank) {
                start = at;
            }
        }
        if (start >= 0) {
            spans.add(new int[] {start, stop});
        }
        return spans;
    }

    private static @Nullable Part lead(final String text) {
        for (final Part part : Part.values()) {
            if (part != Part.COVERS && part.leading() && text.startsWith(part.label())) {
                return part;
            }
        }
        return null;
    }

    /** The index of the first heading of the first or second level, or the line count. */
    private int firstHeading() {
        for (int at = 0; at < lines.size(); at++) {
            if (endsSection(at)) {
                return at;
            }
        }
        return lines.size();
    }

    /** The index of a section's heading outside code blocks, or -1. */
    private int heading(final String name) {
        for (int at = 0; at < lines.size(); at++) {
            if (!code[at] && name.equals(headingName(lines.get(at).text()))) {
                return at;
            }
        }
        return -1;
    }

    /**
     * The index after a section's last line: the next heading of the first or second level outside
     * code blocks, or the end.
     */
    private int sectionEnd(final int heading) {
        for (int at = heading + 1; at < lines.size(); at++) {
            if (endsSection(at)) {
                return at;
            }
        }
        return lines.size();
    }

    /**
     * The lines a Setext heading opens: the first line of the paragraph above an underline of
     * {@code =} (level 1) or {@code -} (level 2), outside code blocks. It ends the section above it
     * as a heading of its level does, and names no section of the skeleton.
     */
    private static boolean[] setextStarts(final List<Line> lines, final boolean[] code) {
        final boolean[] starts = new boolean[lines.size()];
        for (int at = 1; at < lines.size(); at++) {
            if (code[at]
                    || code[at - 1]
                    || !setext(lines.get(at - 1).text(), lines.get(at).text())) {
                continue;
            }
            int first = at - 1;
            while (first > 0
                    && !code[first - 1]
                    && !lines.get(first - 1).blank()
                    && shape(lines.get(first - 1).text()) == null
                    && !NOT_A_PARAGRAPH.matcher(lines.get(first - 1).text()).find()) {
                first--;
            }
            starts[first] = true;
        }
        return starts;
    }

    /** Whether a line outside code blocks is a heading of the first or second level. */
    private boolean endsSection(final int at) {
        if (setextStart[at]) {
            return true;
        }
        final Shape shape = code[at] ? null : shape(lines.get(at).text());
        return shape != null && shape.level() <= 2;
    }

    /**
     * Which lines stand in a code block. A fence that is never closed opens none: Markdown would
     * run it to the body's end, but then a write over the part above it would take every section
     * after it, so its headings stay sections for reads and writes alike.
     */
    private static boolean[] code(final List<Line> lines) {
        final boolean[] code = new boolean[lines.size()];
        int at = 0;
        while (at < lines.size()) {
            final Fence fence = new Fence();
            if (!fence.inside(lines.get(at).text())) {
                at++;
                continue;
            }
            int close = -1;
            for (int next = at + 1; next < lines.size() && close < 0; next++) {
                fence.inside(lines.get(next).text());
                if (!fence.open()) {
                    close = next;
                }
            }
            if (close < 0) {
                at++;
                continue;
            }
            java.util.Arrays.fill(code, at, close + 1, true);
            at = close + 1;
        }
        return code;
    }

    /** A second-level heading's name as Markdown reads it, or null for any other line. */
    private static @Nullable String headingName(final String text) {
        final Shape shape = shape(text);
        return shape != null && shape.level() == 2 ? shape.name() : null;
    }

    /**
     * A heading as Markdown reads it: its level and its name.
     *
     * @param level the number of hashes
     * @param name the text between the hashes and an optional closing run of hashes
     */
    private record Shape(int level, String name) {}

    /**
     * Reads a line as Markdown reads a heading: indented by three spaces at most, one to six
     * hashes, then a space, a tab or the line's end, and an optional closing run of hashes; null
     * for any other line.
     */
    private static @Nullable Shape shape(final String text) {
        final int indent = Fence.indent(text);
        if (indent > 3) {
            return null;
        }
        int hashes = 0;
        while (indent + hashes < text.length() && text.charAt(indent + hashes) == '#') {
            hashes++;
        }
        final int after = indent + hashes;
        if (hashes == 0
                || hashes > 6
                || after < text.length()
                        && text.charAt(after) != ' '
                        && text.charAt(after) != '\t') {
            return null;
        }
        final String rest = text.substring(after).strip();
        final String name =
                ONLY_HASHES.matcher(rest).matches()
                        ? ""
                        : CLOSING_HASHES.matcher(rest).replaceFirst("").strip();
        return new Shape(hashes, name);
    }

    /** Whether a heading is written as the planner writes one: two hashes, a space and a name. */
    private static boolean written(final String text, final Shape shape) {
        return shape.level() == 2
                && !shape.name().isEmpty()
                && text.stripTrailing().equals("## " + shape.name());
    }

    private String joined(final int from, final int to) {
        final StringBuilder text = new StringBuilder();
        for (final Line line : lines.subList(from, to)) {
            text.append(line.text()).append('\n');
        }
        return text.toString();
    }

    /**
     * Tells code blocks apart as Markdown does: a fence of three or more backticks or tildes,
     * indented by three spaces at most (a tab reaches the fourth column), closed by a bare fence of
     * the same kind at least as long; a backtick fence whose words after it hold a backtick is
     * inline code, no fence.
     */
    static final class Fence {

        private char kind;

        private int length;

        /** Whether the line opens, closes or stands inside a code block. */
        boolean inside(final String text) {
            final int indent = indent(text);
            if (indent > 3) {
                return length > 0;
            }
            final String bare = text.substring(indent);
            final int run = run(bare);
            if (length > 0) {
                if (run >= length && bare.charAt(0) == kind && bare.substring(run).isBlank()) {
                    length = 0;
                }
                return true;
            }
            if (run >= 3 && (bare.charAt(0) != '`' || bare.indexOf('`', run) < 0)) {
                kind = bare.charAt(0);
                length = run;
                return true;
            }
            return false;
        }

        boolean open() {
            return length > 0;
        }

        /** Whether a line is a fence of the open block's kind, at least as long as its opener. */
        private boolean ofItsKind(final String text) {
            final int indent = indent(text);
            if (length == 0 || indent > 3) {
                return false;
            }
            final String bare = text.substring(indent);
            return run(bare) >= length && bare.charAt(0) == kind;
        }

        /**
         * A line's indent in columns as Markdown counts it, counting spaces; a tab in it reaches
         * the fourth column, so it counts as four.
         */
        private static int indent(final String text) {
            int spaces = 0;
            while (spaces < text.length() && text.charAt(spaces) == ' ') {
                spaces++;
            }
            return spaces < text.length() && text.charAt(spaces) == '\t' ? 4 : spaces;
        }

        private static int run(final String bare) {
            if (bare.isEmpty() || bare.charAt(0) != '`' && bare.charAt(0) != '~') {
                return 0;
            }
            int run = 0;
            while (run < bare.length() && bare.charAt(run) == bare.charAt(0)) {
                run++;
            }
            return run;
        }
    }
}
