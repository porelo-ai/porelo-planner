package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.SaveOrder;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** Guards what a save on the call is kept in order by before its commands are made. */
class SaveNamesTest {

    private static Issue issue(final String id, final List<String> blockedBy) {
        return new Issue(
                id, "porelo-store", "Issue " + id, "Idea", null, blockedBy, null, null, "");
    }

    private static Board board(final Issue... issues) {
        return new Board(
                new Revision("r0"),
                new Workflow(List.of("Idea", "Done"), List.of(), List.of("Done")),
                List.of(),
                List.of(issues),
                ProjectRepository.named(List.of("porelo-store")));
    }

    @Test
    void theBlockersOfAnItemKeepWhatTheirChainReads() {
        // Harm: two saves side by side each add one link, each sees no ring, and together they
        // close one, so none of the issues can ever start.
        final Board board =
                board(
                        issue("AA1", List.of()),
                        issue("AB2", List.of("AC3")),
                        issue("AC3", List.of()),
                        issue("AD4", List.of("AA1")));

        final SaveOrder.Names first =
                SaveNames.all(
                        List.of(
                                SaveNames.items(board, Set.of("AA1")),
                                SaveNames.blockers(board, "AA1", List.of("AB2"))));
        final SaveOrder.Names second =
                SaveNames.all(
                        List.of(
                                SaveNames.items(board, Set.of("AC3")),
                                SaveNames.blockers(board, "AC3", List.of("AD4"))));

        assertThat(first.read()).as("the chain the rule walks").contains("AC3");
        assertThat(second.written()).as("what the other save writes").contains("AC3");
    }
}
