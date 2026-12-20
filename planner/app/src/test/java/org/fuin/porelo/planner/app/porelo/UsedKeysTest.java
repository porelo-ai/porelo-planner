package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.TaskRecord;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.PoreloStarts.Refusal.CallerKeyUsed;
import org.fuin.porelo.planner.core.porelo.PoreloStarts.UsedKey;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What a used key stands for, and which container is removed for it. */
class UsedKeysTest {

    private static final String TASK = "porelo-example_ahead-1f444a4c";

    private static final String KEY = "65fdedb7-337e-4c65-9cd2-229bb2097ef9";

    private static final String EARLIER = "b4b28878-4216-4d23-b152-58a045ed0b2b";

    private static final Instant CLAIMED = Instant.parse("2026-12-20T18:15:27.267Z");

    /** The container a failed Start left, as porelod lists it. */
    private final Map<String, Object> row = new LinkedHashMap<>();

    private final List<TaskRecord> records = new ArrayList<>();

    private final Map<String, Object> removal = new LinkedHashMap<>();

    private Instant now = Instant.parse("2026-12-20T18:16:41Z");

    private boolean listed = true;

    private final FakeCalls calls =
            new FakeCalls(
                    method ->
                            method.equals("Remove")
                                    ? removal
                                    : Map.of("tasks", listed ? List.of(row) : List.of()));

    @BeforeEach
    void aFailedStartUnderTheNameOfARemovedTask() {
        row.put("name", TASK);
        row.put("project", "example");
        row.put("callerKey", KEY);
        row.put("running", false);
        row.put("since", "2026-12-20T18:15:56Z");
        row.put("lastWrote", "");
        row.put("agentEnded", null);
        row.put("ended", null);
        row.put("landed", List.of());
        records.add(record(EARLIER, "2026-12-20T18:13:37Z", "2026-12-20T18:13:40Z"));
        removal.put("outcome", "STOPPED");
        removal.put("removed", true);
        removal.put("work", "");
    }

    private static TaskRecord record(
            final String key, final String started, final @Nullable String ended) {
        return new TaskRecord(
                TASK,
                "ahead-1f444a4c",
                "example",
                null,
                List.of(),
                Instant.parse(started),
                ended == null ? null : Instant.parse(ended),
                ended == null ? null : TaskRecord.End.STOPPED,
                List.of(),
                key);
    }

    private UsedKey settled(final boolean ended) {
        return new UsedKeys(calls, (project, since) -> records, Clock.fixed(now, ZoneOffset.UTC))
                .settled("example", KEY, new CallerKeyUsed(TASK, CLAIMED, ended));
    }

    private void nothingIsRemoved() {
        assertThat(calls.asked).as("nothing is removed").noneMatch(a -> a.startsWith("Remove"));
    }

    @Test
    void whatAFailedStartLeftIsRemovedWithoutForce() {
        // Harm: the stopped container holds the branch, so the person's start is refused too.
        assertThat(settled(true)).isEqualTo(new UsedKey.Free());

        assertThat(calls.asked)
                .as("that one container, by no force and no rescue")
                .endsWith("Remove {task=" + TASK + "}");
    }

    @Test
    void aTaskWithARecordByTheKeyRan() {
        // Harm: a task that did the work is removed, or the same work starts twice.
        records.add(record(KEY, "2026-12-20T18:15:50Z", "2026-12-20T18:15:56Z"));

        assertThat(settled(true)).isEqualTo(new UsedKey.Ran(TASK));
        nothingIsRemoved();
    }

    @Test
    void aTaskThatIsUpRuns() {
        row.put("running", true);

        assertThat(settled(false)).isEqualTo(new UsedKey.Ran(TASK));
        nothingIsRemoved();
    }

    @ParameterizedTest
    @CsvSource({"false, true", "false, false", "true, true", "true, false"})
    void aStartStillUnderWayIsWaitedFor(final boolean ended, final boolean stands) {
        // Harm: the person is asked, or the container removed, while its run is about to begin.
        listed = stands;
        row.put("since", "");

        assertThat(settled(ended)).isEqualTo(new UsedKey.Unsettled());
        nothingIsRemoved();
    }

    @Test
    void aContainerThatNeverCameUpAsksThePersonInTheEnd() {
        // Harm: the issue stands still with no word.
        row.put("since", "");
        now = CLAIMED.plusSeconds(3600);

        assertThat(settled(true)).isInstanceOf(UsedKey.Kept.class);
        nothingIsRemoved();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"wrote", "agent", "declared", "landed", "other key", "older", "ran", "runs"})
    void aTaskThatMayHaveRunIsNeverRemoved(final String sign) {
        // Harm: a workspace with work in it is destroyed.
        switch (sign) {
            case "wrote" -> row.put("lastWrote", "2026-12-20T18:15:55Z");
            case "agent" -> row.put("agentEnded", Map.of("finished", true));
            case "declared" -> row.put("ended", Map.of("outcome", "DONE"));
            case "landed" -> row.put("landed", List.of(Map.of("commit", "c0")));
            case "other key" -> row.put("callerKey", EARLIER);
            case "older" -> row.put("since", "2026-12-20T18:15:26Z");
            case "ran" ->
                    records.add(record(EARLIER, "2026-12-20T18:15:50Z", "2026-12-20T18:15:56Z"));
            default -> records.add(record(EARLIER, "2026-12-20T18:13:37Z", null));
        }

        assertThat(settled(true)).isInstanceOf(UsedKey.Kept.class);
        nothingIsRemoved();
    }

    @Test
    void aTaskThatIsGoneLeavesNothing() {
        listed = false;
        now = CLAIMED.plusSeconds(3600);

        assertThat(settled(true)).isEqualTo(new UsedKey.Free());
        nothingIsRemoved();
    }

    @Test
    void aRemovalPoreloRefusesIsToldWithItsReason() {
        removal.put("outcome", "HOLDS_WORK");
        removal.put("removed", false);
        removal.put("work", "2 commits");

        assertThat(settled(true))
                .isInstanceOfSatisfying(
                        UsedKey.Kept.class,
                        kept -> assertThat(kept.why()).contains(TASK, "HOLDS_WORK", "2 commits"));
    }

    @Test
    void anUnreadablePoreloIsAskedAgain() {
        // Harm: one read fails, and the person is asked for a task that runs.
        final TaskRecords broken =
                (project, since) -> {
                    throw new TaskRecords.Unanswered("no records");
                };

        assertThat(
                        new UsedKeys(calls, broken, Clock.systemUTC())
                                .settled("example", KEY, new CallerKeyUsed(TASK, CLAIMED, true)))
                .isEqualTo(new UsedKey.Unsettled());
        assertThat(
                        new UsedKeys(
                                        FakeCalls.silent(),
                                        (project, since) -> records,
                                        Clock.systemUTC())
                                .settled("example", KEY, new CallerKeyUsed(TASK, CLAIMED, true)))
                .isEqualTo(new UsedKey.Unsettled());
        nothingIsRemoved();
    }
}
