package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import org.fuin.porelo.planner.core.BoardTextCheck;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.StoryFromIssues;
import org.fuin.porelo.planner.store.TextEdit;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;

/**
 * Runs the board's text check on what a write adds, against the parts the board holds, and turns
 * its findings into the refusals the description names: a dated line refuses the write ({@code
 * TextDated}), a line naming who asked for it refuses it until the caller confirms ({@code
 * TextNeedsConfirm}). Every write of a text calls it before anything is written.
 */
final class BoardTextChecks {

    /** The item a finding names while the item is not yet made. */
    static final String NEW = "new";

    /** The name of the refusal of a dated line. */
    static final String DATED = "TextDated";

    /** The name of the refusal of a line naming who asked, until the caller confirms it. */
    static final String NEEDS_CONFIRM = "TextNeedsConfirm";

    /** The part a title is checked as, a single line. */
    private static final String TITLE = "title";

    private BoardTextChecks() {}

    /**
     * Refuses a write whose findings hold a dated line, or a line naming who asked for it while the
     * caller has not confirmed it.
     *
     * @param findings the findings of every part the write adds or changes
     * @param confirm whether the caller confirmed the lines naming who asked for them
     * @throws Refusal {@code TextDated} naming the first dated line's item, part, line and text;
     *     {@code TextNeedsConfirm} naming the item and every such line
     */
    static void judge(final List<BoardTextCheck.Finding> findings, final boolean confirm) {
        final List<String> warnings = new ArrayList<>();
        @Nullable String warned = null;
        for (final BoardTextCheck.Finding finding : findings) {
            if (finding.kind() == BoardTextCheck.Kind.TEXT_DATED) {
                // The first dated line is named, so the caller repairs it and sends again.
                final Map<String, Object> parameters = new LinkedHashMap<>();
                parameters.put("item", finding.item());
                parameters.put("part", finding.part());
                parameters.put("line", finding.line());
                parameters.put("text", finding.text());
                throw new Refusal(
                        DATED,
                        HttpStatus.UNPROCESSABLE_CONTENT,
                        "A line the write adds or changes carries a date.",
                        parameters);
            }
            if (warned == null) {
                warned = finding.item();
            }
            warnings.add(finding.part() + " line " + finding.line() + ": " + finding.text());
        }
        if (warned != null && !confirm) {
            throw new Refusal(
                    NEEDS_CONFIRM,
                    HttpStatus.CONFLICT,
                    "A line the write adds or changes names who asked for it; send it again"
                            + " confirmed to write it.",
                    Map.of("item", warned, "warnings", List.copyOf(warnings)));
        }
    }

    /**
     * The findings of a change of a story's or an issue's text, each part against the part the
     * board holds; a part removed adds nothing.
     *
     * @param board the board the change is judged against
     * @param id the item's id
     * @param edit the change, its title without the spaces around it
     * @return the findings, in the order the parts are named
     */
    static List<BoardTextCheck.Finding> edit(
            final Board board, final String id, final TextEdit edit) {
        final @Nullable Issue issue = board.issue(id).orElse(null);
        final @Nullable Story story = issue == null ? board.story(id).orElse(null) : null;
        final @Nullable String title =
                issue != null ? issue.title() : story != null ? story.title() : null;
        final String text = issue != null ? issue.text() : story != null ? story.description() : "";
        return edit(id, title, text, edit);
    }

    /**
     * The findings of a change of an item's text against the title and text given, such as those
     * the writes before it leave.
     *
     * @param id the item's id
     * @param title the title it holds, or null for none
     * @param text the text it holds
     * @param edit the change, its title without the spaces around it
     * @return the findings, in the order the parts are named
     */
    static List<BoardTextCheck.Finding> edit(
            final String id, final @Nullable String title, final String text, final TextEdit edit) {
        return edit(id, title, text, edit, UnaryOperator.identity());
    }

    /**
     * The findings of an edit of an issue's text whose sections repeat words of the issue itself:
     * those words are no new prose, wherever they stand.
     *
     * @param id the issue's id
     * @param text the text it holds
     * @param edit the edit, which leaves the title
     * @param own leaves the repeated words out of a section's text
     * @return the findings, in the order the parts are named
     */
    static List<BoardTextCheck.Finding> edit(
            final String id,
            final String text,
            final TextEdit edit,
            final UnaryOperator<String> own) {
        return edit(id, null, text, edit, own);
    }

    private static List<BoardTextCheck.Finding> edit(
            final String id,
            final @Nullable String title,
            final String text,
            final TextEdit edit,
            final UnaryOperator<String> own) {
        final List<BoardTextCheck.Finding> findings = new ArrayList<>();
        final String asked = edit.title();
        if (asked != null) {
            findings.addAll(BoardTextCheck.check(id, TITLE, title, asked));
        }
        // The parts are judged in the skeleton's order, so the same body names the same line.
        for (final Map.Entry<TextEdit.Part, String> part :
                new TreeMap<>(edit.written()).entrySet()) {
            findings.addAll(
                    BoardTextCheck.check(
                            id,
                            part.getKey().heading(),
                            IssueTextSplit.part(text, part.getKey()),
                            part.getValue()));
        }
        for (final TextEdit.Section section : edit.sections()) {
            final @Nullable String written = section.text();
            if (written != null) {
                final @Nullable String held = IssueTextSplit.section(text, section.heading());
                findings.addAll(
                        BoardTextCheck.check(
                                id,
                                section.heading(),
                                held == null ? null : own.apply(held),
                                own.apply(written)));
            }
        }
        for (final TextEdit.Paragraph paragraph : edit.paragraphs()) {
            final @Nullable String now = paragraph.now();
            if (now != null) {
                // A loose paragraph is replaced in place, so its original is what it held.
                findings.addAll(BoardTextCheck.check(id, "paragraph", paragraph.text(), now));
            }
        }
        return findings;
    }

    /**
     * The findings of a new issue: its title and every part it is made with.
     *
     * @param title the title
     * @param parts the parts, What must be true among them
     * @return the findings, title first
     */
    static List<BoardTextCheck.Finding> newIssue(
            final String title, final Map<TextEdit.Part, String> parts) {
        final List<BoardTextCheck.Finding> findings =
                new ArrayList<>(BoardTextCheck.check(NEW, TITLE, null, title));
        for (final Map.Entry<TextEdit.Part, String> part : new TreeMap<>(parts).entrySet()) {
            findings.addAll(
                    BoardTextCheck.check(NEW, part.getKey().heading(), null, part.getValue()));
        }
        return findings;
    }

    /**
     * The findings of a new issue as the store makes it.
     *
     * @param issue the checked issue
     * @return the findings, title first
     */
    static List<BoardTextCheck.Finding> newIssue(final NewIssue issue) {
        return newIssue(issue.title(), Map.of(TextEdit.Part.WHAT_MUST_BE_TRUE, issue.mustBeTrue()));
    }

    /**
     * The findings of a new story with its new issues, story first.
     *
     * @param idea the checked idea
     * @return the findings
     */
    static List<BoardTextCheck.Finding> idea(final NewIdea idea) {
        final List<BoardTextCheck.Finding> findings =
                new ArrayList<>(story(idea.title(), idea.gain(), idea.test()));
        idea.issues().forEach(issue -> findings.addAll(newIssue(issue)));
        return findings;
    }

    /**
     * The findings of a new story over issues that stand, whose texts are its own.
     *
     * @param story the checked story
     * @return the findings
     */
    static List<BoardTextCheck.Finding> story(final StoryFromIssues story) {
        return story(story.title(), story.gain(), story.test());
    }

    /**
     * The findings of the first words the person's assistant starts from.
     *
     * @param words the words
     * @return the findings
     */
    static List<BoardTextCheck.Finding> assistant(final String words) {
        return BoardTextCheck.check(NEW, "words", null, words);
    }

    /**
     * The findings of the decision an answer to an analysis's question writes into an issue.
     *
     * @param question the question's key
     * @param decision the decision
     * @return the findings
     */
    static List<BoardTextCheck.Finding> answer(final String question, final String decision) {
        return BoardTextCheck.check(question, "answer", null, decision);
    }

    private static List<BoardTextCheck.Finding> story(
            final String title, final String gain, final String test) {
        final List<BoardTextCheck.Finding> findings =
                new ArrayList<>(BoardTextCheck.check(NEW, TITLE, null, title));
        findings.addAll(BoardTextCheck.check(NEW, TextEdit.Part.GAIN.heading(), null, gain));
        findings.addAll(BoardTextCheck.check(NEW, TextEdit.Part.TEST.heading(), null, test));
        return findings;
    }
}
