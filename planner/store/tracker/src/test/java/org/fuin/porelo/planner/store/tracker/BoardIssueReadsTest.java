package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.fuin.porelo.build.api.ForgeAccess;
import org.fuin.porelo.issues.api.TrackerIssue;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class BoardIssueReadsTest {

    private static final String BOARD = "https://github.com/orgs/example-org/projects/7";

    private static final String SCOPE = "https://github.com/example-org/example-project";

    private static final ForgeAccess ACCESS = new ForgeAccess("https://github.com", "invented");

    private final FakeIssues fake = new FakeIssues();

    private final List<List<String>> asked = new ArrayList<>();

    private List<String> onBoard(final int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(n -> fake.board(BOARD).issue(SCOPE + "#" + n).reference())
                .toList();
    }

    private Function<List<String>, List<@Nullable TrackerIssue>> asking() {
        return references -> {
            asked.add(references);
            return fake.boardIssues(ACCESS, BOARD, references);
        };
    }

    private static RuntimeException refused(final String why) {
        return new IllegalStateException(why);
    }

    @Test
    void manyIssuesAreAskedInCallsOfAtMostAHundredEachReadOnce() {
        // Harm: a save of many items is refused by the service for naming more than it takes, or
        // reads an issue twice.
        final List<String> references = onBoard(250);
        final List<String> twice = new ArrayList<>(references);
        twice.add(references.get(0));

        final Map<String, @Nullable TrackerIssue> read =
                BoardIssueReads.read(twice, asking(), BoardIssueReadsTest::refused);

        assertThat(asked)
                .as("the calls' sizes")
                .extracting(List::size)
                .containsExactly(100, 100, 50);
        assertThat(read.keySet()).as("every issue, once").containsExactlyElementsOf(references);
    }

    @Test
    void anAnswerShorterThanAskedIsAskedAgainForTheRest() {
        // Harm: issues the service left out of a cut answer are taken as gone from the board.
        final List<String> references = onBoard(5);
        fake.boardIssuesAnswered(2);

        final Map<String, @Nullable TrackerIssue> read =
                BoardIssueReads.read(references, asking(), BoardIssueReadsTest::refused);

        assertThat(asked)
                .as("each call asks for the rest")
                .containsExactly(references, references.subList(2, 5), references.subList(4, 5));
        assertThat(read.values())
                .as("every issue answered")
                .allSatisfy(issue -> assertThat(BoardIssueReads.onBoard(issue)).isTrue());
    }

    @Test
    void anIssueTheTrackerDoesNotHoldOrNotOnTheBoardIsNotOnIt() {
        // Harm: an issue a person deleted or took off the board is written to as if it stood there.
        final List<String> references = new ArrayList<>(onBoard(1));
        references.add(fake.repositoryIssue(SCOPE + "#2").reference());
        references.add(SCOPE + "#3");

        final Map<String, @Nullable TrackerIssue> read =
                BoardIssueReads.read(references, asking(), BoardIssueReadsTest::refused);

        assertThat(read.get(SCOPE + "#3")).as("the tracker holds none").isNull();
        assertThat(references)
                .as("on the board")
                .extracting(reference -> BoardIssueReads.onBoard(read.get(reference)))
                .containsExactly(true, false, false);
    }

    @Test
    void anAnswerOfNoneIsRefusedRatherThanAskedAgainWithoutEnd() {
        // Harm: a save holds its lock for good while the tracker answers none of the issues asked.
        final List<String> references = onBoard(2);

        assertThatThrownBy(
                        () ->
                                BoardIssueReads.read(
                                        references,
                                        each -> {
                                            asked.add(each);
                                            return List.of();
                                        },
                                        BoardIssueReadsTest::refused))
                .as("refused")
                .isInstanceOf(IllegalStateException.class);
        assertThat(asked).as("asked once").hasSize(1);
    }

    @Test
    void anAnswerNamingAnotherIssueOrMoreThanAskedIsRefused() {
        // Harm: another issue's board values are taken for the one a save writes.
        final List<String> references = onBoard(2);
        final TrackerIssue other = fake.current(references.get(1));

        assertThatThrownBy(
                        () ->
                                BoardIssueReads.read(
                                        references.subList(0, 1),
                                        each -> List.of(other),
                                        BoardIssueReadsTest::refused))
                .as("another issue answered")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(
                        () ->
                                BoardIssueReads.read(
                                        references.subList(0, 1),
                                        each -> List.of(other, other),
                                        BoardIssueReadsTest::refused))
                .as("more answered than asked")
                .isInstanceOf(IllegalStateException.class);
    }
}
