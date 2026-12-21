package org.fuin.porelo.planner.store.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.IntStream;
import org.fuin.porelo.planner.store.PlanResults;
import org.fuin.porelo.planner.store.PlanStore;
import org.junit.jupiter.api.Test;

/** Results outlive individual plan directories and refuse damaged lines. */
class FilePlanResultsTest {

    // Harm: ending a later plan or restarting loses an earlier plan's measurement.
    @Test
    void distinctResultsSurviveReplacementAndRestartAndOnlyTheLastFiftyRemain() {
        final CrashDisk disk = new CrashDisk();
        final FilePlanResults results = new FilePlanResults(disk, FilePlanResultsTest::key);
        for (int at = 0; at < 52; at++) {
            results.keep(bytes("plan-" + at));
        }
        results.keep(bytes("plan-51"));
        results.keep(bytes("plan-0"));
        disk.crash(false);
        assertThat(new FilePlanResults(disk, FilePlanResultsTest::key).results())
                .as("fifty distinct results survive forced atomic replacement")
                .extracting(FilePlanResultsTest::id)
                .containsExactlyElementsOf(
                        java.util.stream.IntStream.range(2, 52)
                                .mapToObj(at -> "plan-" + at)
                                .toList());
    }

    // Harm: a crash during trimming loses an older forced result.
    @Test
    void aCrashAtEveryReplacementStepOfATrimLeavesThePreviousFiftyResultsWhole() {
        final List<String> fifty =
                IntStream.range(0, PlanResults.MOST).mapToObj(at -> "plan-" + at).toList();
        for (int step = 1; step <= 3; step++) {
            final CrashDisk disk = new CrashDisk();
            final FilePlanResults results = new FilePlanResults(disk, FilePlanResultsTest::key);
            fifty.forEach(id -> results.keep(bytes(id)));
            disk.crashAt(step);
            assertThatThrownBy(() -> results.keep(bytes("plan-" + PlanResults.MOST)))
                    .as("the trim of the oldest is interrupted at durable step %s", step)
                    .isInstanceOf(CrashDisk.Crash.class);
            disk.crash(false);
            assertThat(new FilePlanResults(disk, FilePlanResultsTest::key).results())
                    .as("the previous forced fifty survive step %s", step)
                    .extracting(FilePlanResultsTest::id)
                    .containsExactlyElementsOf(fifty);
        }
    }

    // Harm: one oversized result makes every later read of the file hold it in memory whole.
    @Test
    void aResultOverItsShareIsRefusedAndTheFileStaysAsItWas() {
        final CrashDisk disk = new CrashDisk();
        final FilePlanResults results = new FilePlanResults(disk, FilePlanResultsTest::key);
        results.keep(bytes("plan-0"));
        final byte[] wide = bytes("plan-1" + "a".repeat(PlanResults.MOST_RESULT));
        assertThatThrownBy(() -> results.keep(wide))
                .as("a result over its share of the file's bound is refused")
                .isInstanceOf(PlanStore.Unavailable.class);
        assertThat(results.results())
                .as("the results kept before stand alone")
                .extracting(FilePlanResultsTest::id)
                .containsExactly("plan-0");
    }

    // Harm: a file grown past what fifty real results take is read whole into memory.
    @Test
    void aFileOverItsBoundOrWithALineOverItsShareIsRefused() {
        final StringBuilder over = new StringBuilder();
        for (int at = 0; at < PlanResults.MOST; at++) {
            over.append("plan-").append(at).append("a".repeat(170_000)).append('\n');
        }
        final CrashDisk large = new CrashDisk();
        large.plant("plan-results.jsonl", bytes(over.toString()));
        assertThatThrownBy(() -> new FilePlanResults(large, FilePlanResultsTest::key).results())
                .as("fifty lines over the file's bound are refused")
                .isInstanceOf(PlanStore.Unavailable.class);
        final CrashDisk wide = new CrashDisk();
        wide.plant(
                "plan-results.jsonl", bytes("plan-1" + "a".repeat(PlanResults.MOST_RESULT) + "\n"));
        assertThatThrownBy(() -> new FilePlanResults(wide, FilePlanResultsTest::key).results())
                .as("one line over its share is refused")
                .isInstanceOf(PlanStore.Unavailable.class);
    }

    // Harm: a damaged measurement is silently dropped and changes later promises.
    @Test
    void anUnreadableLineRefusesTheWholeResultFile() {
        final CrashDisk disk = new CrashDisk();
        disk.plant("plan-results.jsonl", bytes("plan-one\nbroken\n"));
        assertThatThrownBy(() -> new FilePlanResults(disk, FilePlanResultsTest::key).results())
                .as("every retained line is validated before any result is answered")
                .isInstanceOf(PlanStore.Unavailable.class);
    }

    private static byte[] bytes(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** A result {@code plan-<seconds><letters>} ended that many seconds after the epoch. */
    private static PlanResults.Key key(final byte[] bytes) {
        final String id = id(bytes);
        return new PlanResults.Key(
                id,
                java.time.Instant.EPOCH.plusSeconds(
                        Long.parseLong(id.substring(5).replaceAll("[a-z]+$", ""))));
    }

    private static String id(final byte[] bytes) {
        final String text = new String(bytes, StandardCharsets.UTF_8);
        if (!text.matches("plan-[0-9]+[a-z]*")) {
            throw new IllegalArgumentException("Not a result");
        }
        return text;
    }
}
