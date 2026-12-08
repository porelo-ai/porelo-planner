package org.fuin.porelo.planner.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A command of a group put on the versions the group's own earlier writes left. */
class RebasingTest {

    @Test
    void aStoryListIsJudgedOnTheVersionTheGroupsOwnWriteLeftOfAnIssueItGains() {
        // Harm: a story list refused as changed by the group's own write of the issue it gains, or
        // a story another writer changed since the judging written over.
        final Command list =
                new Command.SetStoryIssues(
                        "g/1",
                        "ST1",
                        List.of("AB1", "AB4"),
                        new Basis(
                                Map.of(
                                        "ST1", new Version("st1-seen"),
                                        "AB4", new Version("ab4-seen"),
                                        "ST2", new Version("st2-seen"))),
                        Recheck.none());

        final Command rebased =
                Rebasing.of(
                        list, Map.of("AB4", new Version("ab4-written"), "XY9", new Version("x")));

        assertThat(rebased.basis().items())
                .as("the issue on the version the group's write left, the rest as judged")
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "ST1", new Version("st1-seen"),
                                "AB4", new Version("ab4-written"),
                                "ST2", new Version("st2-seen")));
        assertThat(Rebasing.of(list, Map.of("XY9", new Version("x"))))
                .as("a command the group's writes left no version of is kept as it is")
                .isSameAs(list);
    }
}
