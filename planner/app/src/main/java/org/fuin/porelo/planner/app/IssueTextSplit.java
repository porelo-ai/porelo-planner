package org.fuin.porelo.planner.app;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.github.BodySections;
import org.jspecify.annotations.Nullable;

/**
 * Splits an issue's text into the parts setIssueText writes, with the one reader that writes them,
 * so a part is read as it is written.
 */
final class IssueTextSplit implements AgentReads.Splitter {

    /** The shared splitter. */
    static final IssueTextSplit INSTANCE = new IssueTextSplit();

    private IssueTextSplit() {}

    @Override
    public AgentReads.Split split(final String text) {
        final BodySections sections;
        try {
            sections = BodySections.read(text);
        } catch (final BodySections.TooLong e) {
            return AgentReads.Split.ambiguous("The text is longer than a body holds.");
        }
        final var ambiguity = sections.ambiguity();
        if (ambiguity.isPresent()) {
            return AgentReads.Split.ambiguous(ambiguity.get());
        }
        // A nameable own heading standing twice cannot be told apart by an edit; any other heading
        // is left out.
        try {
            sections.ownSections();
        } catch (final IllegalArgumentException e) {
            return AgentReads.Split.ambiguous(String.valueOf(e.getMessage()));
        }
        final Map<String, String> parts = new LinkedHashMap<>();
        for (final TextEdit.Part part : TextEdit.Part.values()) {
            if (part.isOf(TextEdit.Kind.ISSUE)) {
                sections.part(BodySections.Part.of(part))
                        .ifPresent(held -> parts.put(Edits.member(part), held));
            }
        }
        return AgentReads.Split.of(parts);
    }

    /**
     * Answers one named part of a story's or an issue's text as the writer reads it, so a text
     * check compares a write with what the part holds.
     *
     * @param text the item's text
     * @param part the part
     * @return the part's text, or null when the text holds none or cannot be read for certain
     */
    static @Nullable String part(final String text, final TextEdit.Part part) {
        try {
            return BodySections.read(text).part(BodySections.Part.of(part)).orElse(null);
        } catch (final IllegalArgumentException unreadable) {
            // A text that cannot be read holds no part, so every line written is a new one.
            return null;
        }
    }

    /**
     * Answers a section under a heading of the person's own as the writer reads it.
     *
     * @param text the item's text
     * @param heading the section's heading
     * @return the section's text, or null when the text holds none or cannot be read for certain
     */
    static @Nullable String section(final String text, final String heading) {
        try {
            return BodySections.read(text).section(heading).orElse(null);
        } catch (final IllegalArgumentException unreadable) {
            return null;
        }
    }

    /** Answers editable sections through the same parser used for the named parts. */
    static Map<String, String> ownSections(final String text) {
        return BodySections.read(text).ownSections();
    }

    /** Answers exact loose paragraph targets through the writer's parser. */
    static List<String> paragraphs(final String text) {
        return BodySections.read(text).looseParagraphs();
    }
}
