package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;

/**
 * What each write path costs on a board of real size, as {@code write-path-counts.txt} says it for
 * one item and for four side by side: the saves, the calls to the tracker by method, the reads
 * before and after a save's first write, the helpers asked by kind, the requests made while the
 * work record was locked, the call's time, and what the looks asked for cost after it. A path that
 * takes one item is called four times in a row.
 *
 * <p>The tracker, the helpers, the pace, the call's hold, its budget and the outbox run on one
 * clock, so a call's time repeats exactly. These still take the machine's time, none of them in a
 * call that no other call blocks: the store's wait for its own lock and for a read of another
 * thread, the thread and the stamps of a whole read; the record's steps of 50 ms while its lock is
 * held, its drain and its wait for a save in flight; the command runner's drain; the event streams;
 * the stamps a run writes. Not run here are the helpers' processes, the HTTP client and its limits,
 * the lock file of a project and the timers of the watches.
 */
class WritePathCountsTest {

    private static final String EXPECTED = "write-path-counts.txt";

    private static final Pattern PART = Pattern.compile("([a-z ]+) (\\d+) in (\\d+) us");
    private static final Pattern WHOLE = Pattern.compile("took (\\d+) us");
    private static final Pattern OWN = Pattern.compile("not named (-?\\d+) us");

    @TempDir Path state;

    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    @BeforeEach
    void readTheLog() {
        lines.start();
        ((Logger) LoggerFactory.getLogger(CallLog.class)).addAppender(lines);
        // The project's worker writes a queued save beside the calls, in a line of its own.
        ((Logger) LoggerFactory.getLogger(CommandRunner.class)).addAppender(lines);
    }

    @AfterEach
    void leaveTheLog() {
        ((Logger) LoggerFactory.getLogger(CallLog.class)).detachAppender(lines);
        ((Logger) LoggerFactory.getLogger(CommandRunner.class)).detachAppender(lines);
    }

    static Stream<WritePaths.Entry> driven() {
        return WritePaths.ALL.stream().filter(entry -> entry.drive() != null);
    }

    /** The rows of the file, each path's two lines by its name. */
    private static Map<String, String> expected() throws IOException {
        final Map<String, String> rows = new LinkedHashMap<>();
        try (InputStream in =
                Objects.requireNonNull(
                        WritePathCountsTest.class.getResourceAsStream("/" + EXPECTED), EXPECTED)) {
            String name = "";
            for (final String line :
                    new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList()) {
                if (line.startsWith("  ")) {
                    rows.merge(name, line, (a, b) -> a.isEmpty() ? b : a + "\n" + b);
                } else if (!line.isBlank() && !line.startsWith("#")) {
                    name = line;
                    assertThat(rows.put(name, "")).as("one row of %s", name).isNull();
                }
            }
        }
        return rows;
    }

    private WritePathRig.Counts measured(final WritePaths.Entry entry, final int items)
            throws Exception {
        try (WritePathRig rig =
                new WritePathRig(state.resolve(String.valueOf(System.nanoTime())))) {
            final WritePathRig.Call call =
                    Objects.requireNonNull(entry.drive()).prepare(rig, items);
            lines.list.clear();
            final WritePathRig.Counts counts = rig.measure(call);
            holdsEverything(entry, counts);
            namedEverything(entry);
            return counts;
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("driven")
    void aPathCostsWhatItsRowSaysForOneItemAndForFour(final WritePaths.Entry entry)
            throws Exception {
        // Harm: a write that asks the tracker or a helper once more for each item, reads the board
        // once
        // more, or holds the record's lock over more of it, seen only on the real board.
        // Harm also: a wait nobody named hidden in the planner's own work, or a request the call's
        // log line leaves out, so the line of a slow call points at the wrong part.
        final String row = "  one:  " + measured(entry, 1) + "\n  four: " + measured(entry, 4);

        assertThat(row).as(entry.name()).isEqualTo(expected().get(entry.name()));
    }

    @Test
    void everyRowIsOfADrivenPath() throws Exception {
        // Harm: a row nobody measures read as what a path costs.
        assertThat(expected().keySet())
                .as("the rows, one of each driven path, in its order")
                .containsExactlyElementsOf(driven().map(WritePaths.Entry::name).toList())
                .contains("saveMoves");
    }

    @Test
    void noFurtherPathAsksTheTrackerWhileTheWorkRecordIsLocked() throws Exception {
        // Harm: one slow answer of the tracker stops every save of the project, on one path more
        // than is known, or a path freed of it falls back unseen.
        final Pattern locked =
                Pattern.compile("^  (one|four): .* in lock [1-9]\\d* ", Pattern.MULTILINE);
        final Map<String, Long> rows = new LinkedHashMap<>();
        expected()
                .forEach(
                        (path, both) -> {
                            final long asking = locked.matcher(both).results().count();
                            if (asking > 0) {
                                rows.put(path, asking);
                            }
                        });

        assertThat(rows.keySet())
                .as("the paths with a call to the tracker inside the lock")
                .containsExactlyElementsOf(SavesSideBySideGoals.ASK_IN_THE_LOCK);
        assertThat(rows.values())
                .as("the rows of each, for one item and for four")
                .allMatch(asking -> asking == 2L);
    }

    @Test
    void aSavesTimeIsTheSameEveryTimeThoughItsCallsRunSideBySide() throws Exception {
        // Harm: a path's time set by which thread the machine ran first, so a slower path passes
        // and a good one fails by chance.
        final WritePaths.Entry lanes = named("saveMoves, as many closed beside them");
        final String first = measured(lanes, 4).toString();

        for (int again = 0; again < 2; again++) {
            assertThat(measured(lanes, 4)).as("run %s", again).hasToString(first);
        }
    }

    @Test
    void aSecondRequestOfAWriteChangesItsRow() throws Exception {
        // Harm: a table that stays green whatever a path asks the tracker.
        final WritePaths.Entry entry = named("moveIssues");
        try (WritePathRig rig = new WritePathRig(state.resolve("twice"))) {
            final WritePathRig.Call call = Objects.requireNonNull(entry.drive()).prepare(rig, 1);
            rig.tracker.sendEachWriteTwice();

            assertThat("  one:  " + rig.measure(call))
                    .as("the row of a write that is sent twice")
                    .isNotEqualTo(expected().get(entry.name()).lines().toList().getFirst())
                    .contains("execute 2");
        }
    }

    /**
     * A save on the call takes its place by the names told before it is judged. One it writes but
     * did not name lets another save of that item be written beside it.
     */
    private void namedEverything(final WritePaths.Entry entry) {
        assertThat(
                        lines.list.stream()
                                .map(ILoggingEvent::getFormattedMessage)
                                .filter(line -> line.contains("did not name")))
                .as("what %s writes without having named it", entry.name())
                .isEmpty();
    }

    /** Every moment and every request of the calls just measured stands in their log lines. */
    private void holdsEverything(final WritePaths.Entry entry, final WritePathRig.Counts counts) {
        final List<String> written =
                lines.list.stream()
                        .filter(
                                event ->
                                        event.getLoggerName().equals(CallLog.class.getName())
                                                || event.getFormattedMessage()
                                                        .startsWith("Wrote queued group "))
                        .map(ILoggingEvent::getFormattedMessage)
                        .toList();
        if (written.isEmpty()) {
            // The ticks, the opening, the resume and a read beside its call are no HTTP call.
            assertThat(entry.operations())
                    .as("%s writes no line", entry.name())
                    .isSubsetOf("refreshProject");
            return;
        }
        final Map<String, Integer> parts = new LinkedHashMap<>();
        long whole = 0;
        for (final String line : written) {
            final Matcher took = WHOLE.matcher(line);
            final Matcher own = OWN.matcher(line);
            assertThat(took.find() && own.find()).as("the line's times: %s", line).isTrue();
            long named = 0;
            final Matcher part = PART.matcher(line);
            while (part.find()) {
                parts.merge(part.group(1).strip(), Integer.parseInt(part.group(2)), Integer::sum);
                named += Long.parseLong(part.group(3));
            }
            assertThat(named + Long.parseLong(own.group(1)))
                    .as("the parts add up to the whole: %s", line)
                    .isEqualTo(Long.parseLong(took.group(1)));
            assertThat(own.group(1))
                    .as("the clock moves for nothing but what has a part: %s", line)
                    .isEqualTo("0");
            whole += Long.parseLong(took.group(1));
        }
        assertThat(whole).as("the lines' time").isEqualTo(counts.millis() * 1000);
        final List<Integer> asked = new ArrayList<>();
        asked.add(parts.get("reads before") + parts.get("reads after"));
        asked.add(parts.get("writes"));
        asked.add(parts.get("token helper"));
        asked.add(parts.get("files helper"));
        assertThat(asked)
                .as("the reads, writes, tokens and files of %s", entry.name())
                .containsExactly(
                        sum(counts.before()) + sum(counts.after()),
                        // The batches an execute carried are counted beside it, no request of their
                        // own.
                        counts.writes().getOrDefault(StandInTracker.EXECUTE, 0),
                        counts.helpers().getOrDefault("token", 0),
                        counts.helpers().getOrDefault("files", 0));
    }

    private static int sum(final Map<String, Integer> counts) {
        return counts.values().stream().mapToInt(Integer::intValue).sum();
    }

    private static WritePaths.Entry named(final String name) {
        return WritePaths.ALL.stream()
                .filter(entry -> entry.name().equals(name))
                .findFirst()
                .orElseThrow();
    }
}
