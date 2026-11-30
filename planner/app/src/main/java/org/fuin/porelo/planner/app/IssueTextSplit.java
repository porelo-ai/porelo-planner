package org.fuin.porelo.planner.app;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.AgentReads;
import org.fuin.porelo.planner.core.Edits;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.github.BodySections;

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

    /** Answers editable sections through the same parser used for the named parts. */
    static Map<String, String> ownSections(final String text) {
        return BodySections.read(text).ownSections();
    }

    /** Answers exact loose paragraph targets through the writer's parser. */
    static List<String> paragraphs(final String text) {
        return BodySections.read(text).looseParagraphs();
    }
}
