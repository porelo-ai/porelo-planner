package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fuin.porelo.planner.core.BoardTextCheck.Finding;
import org.fuin.porelo.planner.core.BoardTextCheck.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Guards changed board prose without refusing unchanged text or technical examples. */
class BoardTextCheckTest {

    /** A new dated sentence must be refused before it reaches the board. */
    @Test
    void anIsoDateInNewProseIsRefused() {
        final String line = "Measured on 2026-11-26.";

        assertThat(BoardTextCheck.check("repo#7", "plan", null, line))
                .as("a new item is checked even when it has no previous text")
                .containsExactly(new Finding(Kind.TEXT_DATED, "repo#7", "plan", 1, line));
    }

    /** A month and day must not bypass the refusal of historical dates. */
    @Test
    void anEnglishMonthBeforeItsDayIsRefused() {
        assertDated("Measured on November 26.");
    }

    /** A day before its month conveys the same date. */
    @Test
    void aDayBeforeItsEnglishMonthIsRefused() {
        assertDated("Measured on 26 November.");
    }

    /** A year after a month date must not conceal it. */
    @Test
    void aDayMonthAndYearAreRefused() {
        assertDated("Measured on 26 November 2026.");
    }

    /** Standard abbreviations and letter case must not bypass the prose rule. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "Nov 26",
                "Nov. 26",
                "26 Nov",
                "26 Nov.",
                "May. 26",
                "26 May.",
                "NOVEMBER 26"
            })
    void aStandardMonthAbbreviationOrCapitalsAreRefused(final String date) {
        assertDated("Measured on " + date + ".");
    }

    /** Code examples may use dates as protocol values or explain the rule itself. */
    @Test
    void anIsoDateInsideAnInlineCodeSpanIsAllowed() {
        assertClean("The protocol version is `2026-11-26`.");
    }

    /** English month dates inside code are examples rather than board history. */
    @Test
    void anEnglishMonthDateInsideAnInlineCodeSpanIsAllowed() {
        assertClean("The example is `November 26`.");
    }

    /** A longer code delimiter may quote a literal backtick beside a date. */
    @Test
    void aCodeSpanWithTwoBackticksMayContainOneBacktickAndADate() {
        assertClean("The example is ``a ` and 2026-11-26``.");
    }

    /** An unclosed delimiter must not exempt the remaining prose. */
    @Test
    void anUnmatchedBacktickDoesNotHideADate() {
        assertDated("A stray ` precedes 2026-11-26.");
    }

    /** Escaping a backtick makes it prose, so it must not hide historical text. */
    @Test
    void escapedBackticksDoNotHideADate() {
        assertDated("A literal \\`2026-11-26\\` is prose.");
    }

    /** A code span can cross a line break without exposing its example date. */
    @Test
    void anInlineCodeSpanMayContinueOntoTheNextLine() {
        assertClean("The example is `a version\n2026-11-26`.");
    }

    /** Separate paragraphs cannot become one code span that conceals dated prose between them. */
    @Test
    void unmatchedBackticksInOtherParagraphsDoNotHideADate() {
        final String line = "Measured on 2026-11-26.";

        assertThat(
                        BoardTextCheck.check(
                                "repo#7",
                                "plan",
                                "",
                                "A stray backtick `.\n \t\n" + line + "\n\nAnother `."))
                .as("a blank paragraph ends the search for a matching inline delimiter")
                .containsExactly(new Finding(Kind.TEXT_DATED, "repo#7", "plan", 3, line));
    }

    /** Backtick fences must protect examples containing dates and attribution phrases. */
    @Test
    void aBacktickFencedBlockIsAllowed() {
        assertClean("```text\n2026-11-26\nNovember 26\nAsked for by Agent Planner\n```");
    }

    /** Tilde fences carry the same protection as backtick fences. */
    @Test
    void aTildeFencedBlockIsAllowed() {
        assertClean("~~~text\n2026-11-26\nNovember 26\nAsked for by Agent Planner\n~~~");
    }

    /** Added code stays code when its opening and closing fences are unchanged lines. */
    @Test
    void unchangedFenceLinesStillProtectANewDate() {
        assertThat(
                        BoardTextCheck.check(
                                "repo#7",
                                "body",
                                "```text\nexample\n```",
                                "```text\nexample\n2026-11-26\n```"))
                .as("code context comes from the whole new part, not only its changed lines")
                .isEmpty();
    }

    /** A shorter fence or a different marker cannot end a longer fenced block. */
    @Test
    void onlyAMatchingFenceOfSufficientLengthEndsTheBlock() {
        assertClean("````text\n```\n2026-11-26\n~~~\nNovember 26\n````");
    }

    /** A closed code block must not protect the prose that follows it. */
    @Test
    void proseAfterAFencedBlockIsChecked() {
        final String line = "Measured on 2026-11-26.";

        assertThat(BoardTextCheck.check("repo#7", "body", "", "~~~\nexample\n~~~\n" + line))
                .as("the code exemption ends at its closing fence")
                .containsExactly(new Finding(Kind.TEXT_DATED, "repo#7", "body", 4, line));
    }

    /** An identifier containing a year must not be mistaken for historical prose. */
    @Test
    void aCveIdentifierIsAllowed() {
        assertClean("The subject is CVE-2026-114938.");
    }

    /** An artifact name containing a date remains a technical token. */
    @Test
    void aReleaseFileNameContainingADateIsAllowed() {
        assertClean("Read release-2026-11-26.tar and api.github.com.2026-03-10.json.");
    }

    /** A date substring must not split a longer identifier. */
    @Test
    void aDateAttachedToALongerTokenIsAllowed() {
        assertClean("Read x2026-11-26, 2026-11-26x and \uD801\uDC002026-11-26.");
    }

    /** File paths may include date segments that are the subject of the text. */
    @Test
    void aDateInAPathSegmentIsAllowed() {
        assertClean("Read reports/2026-11-26/result and C:\\reports\\2026-11-26\\result.");
    }

    /** URL paths and query values must not be treated as standalone prose dates. */
    @Test
    void aDateInAUrlIsAllowed() {
        assertClean("Read https://example.org/2026-11-26 and https://example.org/?day=2026-11-26.");
    }

    /** URL query separators need not be followed by a parameter name and an equals sign. */
    @Test
    void aDateAfterAUrlQuerySeparatorIsAllowed() {
        assertClean(
                "Read https://example.org/?2026-11-26 and https://example.org/?first&2026-11-26.");
    }

    /** A relative file name beginning with a date is still one technical token. */
    @Test
    void aDateAtTheStartOfAFileNameIsAllowed() {
        assertClean("Read 2026-11-26.json.");
    }

    /** An English month substring must obey the same token boundaries as an ISO date. */
    @Test
    void anEnglishMonthDateInsideALongerTokenIsAllowed() {
        assertClean("Read xNovember 26 and reports/November 26/result.");
    }

    /** Existing dated lines must never prevent an unrelated edit. */
    @Test
    void anUnchangedDatedLineIsAllowed() {
        assertThat(
                        BoardTextCheck.check(
                                "repo#7",
                                "plan",
                                "Measured on 2026-11-26.\nOld prose.",
                                "Measured on 2026-11-26.\nCurrent prose."))
                .as("only the new prose line is checked")
                .isEmpty();
    }

    /** Moving a line or repeating one already present does not make its text new. */
    @Test
    void aMovedOrRepeatedOldDatedLineIsAllowed() {
        assertThat(
                        BoardTextCheck.check(
                                "repo#7",
                                "plan",
                                "2026-11-26\nCurrent prose.",
                                "Current prose.\n2026-11-26\n2026-11-26"))
                .as("old-line membership, rather than a positional diff, defines unchanged text")
                .isEmpty();
    }

    /** Editing a historical line makes its new wording subject to the prose rule. */
    @Test
    void aChangedDatedLineIsRefused() {
        final String line = "Measured on 2026-11-26, with another sample.";

        assertThat(BoardTextCheck.check("repo#7", "findings", "Measured on 2026-11-26.", line))
                .as("a changed line is checked even when its date was present before")
                .containsExactly(new Finding(Kind.TEXT_DATED, "repo#7", "findings", 1, line));
    }

    /** Attribution language must warn without being elevated to a date refusal. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "Asked for by Agent Planner.",
                "At the request of the operator, the check runs.",
                "It runs as the operator chose.",
                "It runs as the operator decided.",
                "It runs as the operator set it.",
                "It runs by the operator's word.",
                "It runs on the operator's decision.",
                "It runs by the operator’s decision.",
                "Agreed with Agent Frontend in the room.",
                "Settled with Agent Core in the room.",
                "It runs as Agent Planner named it.",
                "It runs on behalf of Agent Core.",
                "(Agent Frontend's reading; more follows.)",
                "(Agent Frontend’s reading; more follows.)"
            })
    void aListedAttributionPhraseIsWarned(final String line) {
        assertThat(BoardTextCheck.check("repo#7", "whatMustBeTrue", "", line))
                .as("the attribution phrase warns while preserving the exact source line")
                .containsExactly(new Finding(Kind.WHO_ASKED, "repo#7", "whatMustBeTrue", 1, line));
    }

    /** Describing a role's current work must remain allowed. */
    @Test
    void theOperatorRentsTheServerDoesNotWarn() {
        assertClean("The operator rents the server.");
    }

    /** A phrase substring in another word does not establish attribution. */
    @Test
    void aPhraseInsideALongerWordDoesNotWarn() {
        assertClean("The task was unasked for by anyone.");
    }

    /** Quoted code may document an attribution phrase without writing it as board prose. */
    @Test
    void anAttributionPhraseInInlineCodeDoesNotWarn() {
        assertClean("The example is `Asked for by Agent Planner`.");
    }

    /** Removing code must not join separated prose fragments into an attribution phrase. */
    @Test
    void codeBetweenPhraseWordsDoesNotCreateAWarning() {
        assertClean("Asked `what` for by the caller.");
    }

    /** An unrelated edit must not warn about attribution in a retained line. */
    @Test
    void anUnchangedAttributionLineDoesNotWarn() {
        assertThat(
                        BoardTextCheck.check(
                                "repo#7",
                                "plan",
                                "Asked for by Agent Planner.\nOld prose.",
                                "Asked for by Agent Planner.\nCurrent prose."))
                .as("unchanged lines are exempt from warnings as well as refusals")
                .isEmpty();
    }

    /** A finding must identify the line the caller can edit, using the new text's numbering. */
    @Test
    void aFindingNamesTheOriginalLineAndItsNewLineNumber() {
        final String line = "  Measured on November 26.  ";

        assertThat(
                        BoardTextCheck.check(
                                "repo#7",
                                "findings",
                                "Kept.\r\nRemoved.",
                                "Kept.\r\nNew prose.\r\n\r\n" + line))
                .as("blank and unchanged lines count, and the source line keeps its whitespace")
                .containsExactly(new Finding(Kind.TEXT_DATED, "repo#7", "findings", 4, line));
    }

    /** Both kinds must be reported when the caller needs to fix a date and review attribution. */
    @Test
    void aLineMayHaveBothARefusalAndAWarning() {
        final String line = "Asked for by Agent Planner on 2026-11-26 and November 26.";

        assertThat(BoardTextCheck.check("repo#7", "plan", "", line))
                .as("each kind is reported once per line, in refusal then warning order")
                .containsExactly(
                        new Finding(Kind.TEXT_DATED, "repo#7", "plan", 1, line),
                        new Finding(Kind.WHO_ASKED, "repo#7", "plan", 1, line));
    }

    /** Titles are prose and must not escape the same date rule. */
    @Test
    void aTitleWithADateIsRefused() {
        final String title = "Follow-ups of November 26";

        assertThat(BoardTextCheck.check("repo#7", "title", "Follow-ups", title))
                .as("a title's finding is on line one")
                .containsExactly(new Finding(Kind.TEXT_DATED, "repo#7", "title", 1, title));
    }

    /** A title cannot open a fenced block that swallows its own prose. */
    @Test
    void aTitleIsCheckedAsOneLineWithoutBlockFences() {
        final String title = "``` November 26";

        assertThat(BoardTextCheck.check("repo#7", "title", "", title))
                .as("a fence opener in a title is not a code block")
                .containsExactly(new Finding(Kind.TEXT_DATED, "repo#7", "title", 1, title));
    }

    /** Separators in a title must not turn its finding into a body-line coordinate. */
    @Test
    void aTitleWithASeparatorStillReportsLineOne() {
        final String title = "Follow-ups\nNovember 26";

        assertThat(BoardTextCheck.check("repo#7", "title", "", title))
                .as("the title remains one source value even when its caller supplies a separator")
                .containsExactly(new Finding(Kind.TEXT_DATED, "repo#7", "title", 1, title));
    }

    /** Ordinary new text must be accepted without findings. */
    @Test
    void cleanNewProseHasNoFindings() {
        assertClean("The planner checks changed text before saving it.");
    }

    /** An empty part has no added or changed prose to judge. */
    @Test
    void removingAllTextHasNoFindings() {
        assertThat(BoardTextCheck.check("repo#7", "plan", "Measured on 2026-11-26.", ""))
                .as("deleting dated text is always possible")
                .isEmpty();
    }

    /** Asserts a refusal for one new prose line while preserving the caller's coordinates. */
    @Test
    void aLowercaseMonthAbbreviationIsAnOrdinaryWord() {
        // Harm: ordinary technical prose is refused as dated.
        assertClean("At most 10 may fail, and 2 mar the log.");
    }

    @Test
    void anIsoDateBeforeAClauseColonIsRefused() {
        assertDated("2026-11-26: fixed the reader.");
    }

    @Test
    void anIsoTimestampIsRefused() {
        assertDated("Seen at 2026-11-26T09:00Z on the box.");
    }

    @Test
    void anOrdinalDayIsRefused() {
        assertDated("It was moved on November 26th.");
    }

    @Test
    void aFourLetterSeptemberIsRefused() {
        assertDated("It was moved on Sept 26.");
    }

    @Test
    void aPortAfterAnIsoDateStaysATechnicalToken() {
        assertClean("The tag 2026-11-26:8080 is a token.");
    }

    private static void assertDated(final String line) {
        assertThat(BoardTextCheck.check("repo#7", "plan", "", line))
                .as("a standalone date in new prose is refused")
                .containsExactly(new Finding(Kind.TEXT_DATED, "repo#7", "plan", 1, line));
    }

    /** Asserts that technical examples and current role statements stay writable. */
    private static void assertClean(final String text) {
        assertThat(BoardTextCheck.check("repo#7", "plan", null, text))
                .as("prose without a standalone date or attribution needs no finding")
                .isEqualTo(List.of());
    }
}
