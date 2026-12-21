package org.fuin.porelo.planner.core.work;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A story's runs stand under their keys, and the story shows the one a person acts on. */
class RunKeysTest {

    @Test
    void aStoryOfWhichNoRunRunsShowsItsNewestRun() {
        // Harm: the story's card shows an old run of no plan while the plan's later run holds
        // what the person last saw happen on the story.
        final Run older = run("00000000-0000-4000-8000-000000000001", null, "2026-01-01T00:00:00Z");
        final Run newer =
                run("00000000-0000-4000-8000-000000000002", "plan-1", "2026-01-02T00:00:00Z");
        final Snapshot record = new Snapshot(1, Map.of("ST1", older, "ST1@plan-1", newer));

        assertThat(RunKeys.shown(record, "ST1", null))
                .as("none runs: the newest")
                .isEqualTo("ST1@plan-1");
        assertThat(RunKeys.shown(record, "ST1", older.id()))
                .as("a run named is the one acted on")
                .isEqualTo("ST1");
        assertThat(RunKeys.shown(record, "ST2", null)).as("no run").isEqualTo("ST2");
    }

    @Test
    void aKeyNamesItsStoryAndItsPlan() {
        // Harm: a run of a plan is read as the story's run of no plan, or a key no run can have
        // is taken from a record.
        assertThat(RunKeys.key("ST1", "plan-1")).as("a plan's run").isEqualTo("ST1@plan-1");
        assertThat(RunKeys.story("porelo#7@plan-1")).as("its story").isEqualTo("porelo#7");
        assertThat(RunKeys.plan("ST1")).as("a run of no plan").isNull();
        assertThat(RunKeys.checked("AA1@plan-1"))
                .as("an issue of no story in a plan")
                .isEqualTo("AA1@plan-1");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> RunKeys.checked("ST1@Plan 1"))
                .as("a plan id of no form")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRunWhoseIssuesWaitIsShownBeforeANewerRunThatRunsNothing() {
        // Harm: the story's card shows an idle plan's run while the person's own run still holds
        // issues back for their blockers, so its stop stops the wrong run.
        final Run waiting =
                held(run("00000000-0000-4000-8000-000000000001", null, "2026-01-01T00:00:00Z"));
        final Run newer =
                run("00000000-0000-4000-8000-000000000002", "plan-1", "2026-01-02T00:00:00Z");
        final Snapshot record = new Snapshot(1, Map.of("ST1", waiting, "ST1@plan-1", newer));

        assertThat(RunKeys.shown(record, "ST1", null))
                .as("the run holding an issue back runs")
                .isEqualTo("ST1");
    }

    /** The run holding AA2 back for AA1. */
    private static Run held(final Run run) {
        return new Run(
                run.id(),
                run.plan(),
                run.story(),
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                run.offers(),
                run.issues(),
                run.stopped(),
                run.halted(),
                run.pending(),
                run.places(),
                run.placeOffers(),
                List.of("AA2"));
    }

    private static Run run(final String id, final @Nullable String plan, final String since) {
        return new Run(
                id,
                plan,
                "ST1",
                "Building",
                "AGENT",
                "",
                "START",
                2,
                List.of(),
                List.of(),
                since,
                List.of(),
                Map.of(),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }
}
