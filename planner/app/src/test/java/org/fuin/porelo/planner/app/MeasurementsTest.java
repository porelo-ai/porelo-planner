package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.ObjectNode;

/**
 * Measures the planner's write calls on the board of real size, in real time, with GitHub's
 * stand-in taking the times of the write-path rig times a factor; it writes one Markdown table. It
 * runs only when {@code -Dporelo.measure=true} is given, and measures the HTTP layer by MockMvc, so
 * what a server on a port adds is not in it.
 *
 * <p>Properties: {@code measure.factor} (default 1), {@code measure.repeats} (10), {@code
 * measure.warmup} (3), {@code measure.out} (the folder of the table), {@code measure.build} (the
 * label of the build) and {@code measure.parts}, a list of {@code calls}, {@code reads}, {@code
 * waiting} and {@code profile}.
 */
@Tag("measure")
@EnabledIfSystemProperty(named = "porelo.measure", matches = "true")
class MeasurementsTest {

    private static final double FACTOR =
            Double.parseDouble(System.getProperty("measure.factor", "1"));
    private static final int REPEATS = Integer.getInteger("measure.repeats", 10);
    private static final int WARMUP = Integer.getInteger("measure.warmup", 3);
    private static final Set<String> PARTS =
            Set.of(System.getProperty("measure.parts", "calls,reads,waiting,profile").split(","));
    private static final Pattern PHASE = Pattern.compile(", ([a-z ]+?) (\\d+) in (\\d+) us");
    private static final Pattern TOOK = Pattern.compile("took (\\d+) us");
    private static final Pattern OWN = Pattern.compile("own work (\\d+) us");

    /** Makes each call write something new, so none of them is a call that changes nothing. */
    private static final java.util.concurrent.atomic.AtomicInteger SEQUENCE =
            new java.util.concurrent.atomic.AtomicInteger();

    @TempDir Path state;

    /** One repeat of a call: its time, the log's phases and the stand-in's own sums. */
    private record Sample(double millis, Map<String, long[]> phases, Map<String, long[]> spent) {}

    private final StringBuilder report = new StringBuilder();
    private final Map<String, List<Sample>> done = new LinkedHashMap<>();

    @Test
    void measure() throws Exception {
        final MeasureRig rig = new MeasureRig(state.resolve("main"), FACTOR);
        final String build = System.getProperty("measure.build", rig.tree.name());
        final String before = load();
        report.append("# Write times, ").append(build).append("\n\n");
        report.append("- Tree: ").append(rig.tree.name()).append("\n");
        report.append("- Factor of the stand-in's times: ").append(FACTOR).append("\n");
        report.append("- Warm-up calls: ")
                .append(WARMUP)
                .append(", measured repeats: ")
                .append(REPEATS)
                .append("\n");
        report.append("- Board: ")
                .append(StandInBoard.ITEMS)
                .append(" items in ")
                .append(StandInBoard.STORIES)
                .append(" stories\n");
        report.append("- Machine load (1, 5, 15 minute averages) before: ")
                .append(before)
                .append(", processors: ")
                .append(Runtime.getRuntime().availableProcessors())
                .append("\n");
        report.append(
                "- Times are real wall-clock milliseconds of the call, at the factor above; the HTTP layer is MockMvc\n\n");
        if (PARTS.contains("calls")) {
            calls(rig);
        }
        if (PARTS.contains("reads")) {
            reads(rig);
        }
        if (PARTS.contains("waiting")) {
            waiting(rig);
        }
        report.append("\n- Machine load after: ").append(load()).append("\n");
        rig.close();
        if (PARTS.contains("profile")) {
            profile();
        }
        final Path out = Path.of(System.getProperty("measure.out", state.toString()));
        Files.createDirectories(out);
        Files.writeString(
                out.resolve("table-" + System.getProperty("measure.label", "run") + ".md"),
                report.toString());
        System.out.println(report);
    }

    // ---- the calls ----

    private void calls(final MeasureRig rig) throws Exception {
        report.append("## Calls alone\n\n");
        scenario(
                rig,
                "board change, four updates (text, size, estimate, blockers)",
                i -> four(rig, 0));
        scenario(rig, "board change, four creates", i -> creates(rig));
        scenario(
                rig,
                "board change that changes nothing",
                i -> {
                    final ObjectNode body = MeasureRig.JSON.createObjectNode();
                    body.withArray("updates")
                            .addObject()
                            .put("issue", StandInBoard.free(30))
                            .put("size", "M");
                    return () -> rig.send("POST", "/changes", List.of(), body.toString());
                });
        scenario(rig, "text save of one issue from the window", i -> text(rig, 40));
        table(new ArrayList<>(done.keySet()));
        for (final String name : done.keySet()) {
            detail(name);
        }
    }

    private void reads(final MeasureRig rig) throws Exception {
        report.append("## Reads alone, then beside a write\n\n");
        final Map<String, Callable<Object>> reads = new LinkedHashMap<>();
        reads.put("board (GET /stories)", () -> rig.send("GET", "/stories", List.of(), ""));
        reads.put("outline (GET /outline)", () -> rig.send("GET", "/outline", List.of(), ""));
        reads.put(
                "query (POST /query)",
                () ->
                        rig.send(
                                "POST",
                                "/query",
                                List.of(),
                                "{\"text\":\"select id from issues\"}"));
        for (final var read : reads.entrySet()) {
            scenario(rig, read.getKey() + ", alone", i -> () -> read.getValue().call());
        }
        for (final var read : reads.entrySet()) {
            final List<Sample> samples = new ArrayList<>();
            for (int i = 0; i < WARMUP + REPEATS; i++) {
                final Sample sample = besideFour(rig, read.getValue());
                if (i >= WARMUP) {
                    samples.add(sample);
                }
            }
            done.put(read.getKey() + ", beside a write", samples);
        }
        table(
                reads.keySet().stream()
                        .flatMap(
                                name ->
                                        List.of(name + ", alone", name + ", beside a write")
                                                .stream())
                        .toList());
        report.append(
                "\nShare of waiting behind the write: (median beside - median alone) / median beside.\n\n");
        report.append("| read | share |\n|---|---|\n");
        for (final String name : reads.keySet()) {
            report.append("| ")
                    .append(name)
                    .append(" | ")
                    .append(share(name + ", alone", name + ", beside a write"))
                    .append(" |\n");
        }
        report.append("\n");
    }

    private void waiting(final MeasureRig rig) throws Exception {
        report.append("## Waiting behind another call\n\n");
        report.append(
                "A second caller's board change of four updates is in flight (it has reached GitHub), and the call named is made.\n\n");
        final List<Sample> text = new ArrayList<>();
        final List<Sample> second = new ArrayList<>();
        for (int i = 0; i < WARMUP + REPEATS; i++) {
            final int round = SEQUENCE.incrementAndGet();
            final Sample one =
                    besideFour(
                            rig,
                            () -> {
                                final String id = StandInBoard.free(40);
                                final String body =
                                        "{\"title\":\"Text "
                                                + round
                                                + "\",\"whatMustBeTrue\":\"It works "
                                                + round
                                                + ".\",\"seen\":"
                                                + rig.seen(List.of(id))
                                                + "}";
                                return rig.send("PUT", "/issues/{id}/text", List.of(id), body);
                            });
            final Sample two = besideFour(rig, four(rig, 10));
            if (i >= WARMUP) {
                text.add(one);
                second.add(two);
            }
        }
        scenario(rig, "text save of one issue, alone (as above)", i -> text(rig, 40));
        done.put("text save, beside a board change", text);
        done.put("board change of four updates on other issues, beside a board change", second);
        scenario(rig, "board change, four updates, on other issues, alone", i -> four(rig, 10));
        table(
                List.of(
                        "text save of one issue, alone (as above)",
                        "text save, beside a board change",
                        "board change, four updates, on other issues, alone",
                        "board change of four updates on other issues, beside a board change"));
        report.append("\n| call | share of its time waiting behind the other call |\n|---|---|\n");
        report.append("| text save | ")
                .append(
                        share(
                                "text save of one issue, alone (as above)",
                                "text save, beside a board change"))
                .append(" |\n");
        report.append("| board change of four updates | ")
                .append(
                        share(
                                "board change, four updates, on other issues, alone",
                                "board change of four updates on other issues, beside a board change"))
                .append(" |\n\n");
        detail("text save, beside a board change");
        detail("board change of four updates on other issues, beside a board change");
    }

    // ---- bodies ----

    /** How often each four issues were changed, so every change differs from the one before. */
    private static final Map<Integer, java.util.concurrent.atomic.AtomicInteger> FOURS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static Callable<Object> four(final MeasureRig rig, final int from) {
        final int i =
                FOURS.computeIfAbsent(from, one -> new java.util.concurrent.atomic.AtomicInteger())
                        .incrementAndGet();
        final ObjectNode body = MeasureRig.JSON.createObjectNode();
        for (int n = 0; n < 4; n++) {
            final ObjectNode update = body.withArray("updates").addObject();
            update.put("issue", StandInBoard.free(from + n));
            update.put("title", "Another " + i + " " + n);
            update.putObject("parts").put("whatMustBeTrue", "It works " + i + ".");
            update.put("size", i % 2 == 0 ? "L" : "S");
            update.put("estimateMinutes", i % 2 == 0 ? 60 : 90);
            update.putArray("blockedBy").add(StandInBoard.free(20 + i % 2));
        }
        return () -> rig.send("POST", "/changes", List.of(), body.toString());
    }

    private static Callable<Object> creates(final MeasureRig rig) {
        final int i = SEQUENCE.incrementAndGet();
        final ObjectNode body = MeasureRig.JSON.createObjectNode();
        for (int n = 0; n < 4; n++) {
            final ObjectNode made = body.withArray("creates").addObject();
            made.put("key", "new" + n).put("repository", "example-app");
            made.put("title", "Made " + i + " " + n).put("size", "S");
            made.putObject("parts").put("whatMustBeTrue", "It works.");
        }
        return () -> rig.send("POST", "/changes", List.of(), body.toString());
    }

    private static Callable<Object> text(final MeasureRig rig, final int at) {
        final int i = SEQUENCE.incrementAndGet();
        final String id = StandInBoard.free(at);
        return () -> {
            final String body =
                    "{\"title\":\"Text "
                            + i
                            + "\",\"whatMustBeTrue\":\"It works "
                            + i
                            + ".\",\"seen\":"
                            + rig.seen(List.of(id))
                            + "}";
            return rig.send("PUT", "/issues/{id}/text", List.of(id), body);
        };
    }

    // ---- running ----

    /** Prepares each repeat (not timed), then times it. */
    @FunctionalInterface
    private interface Prepared {
        Callable<Object> of(int repeat) throws Exception;
    }

    private void scenario(final MeasureRig rig, final String name, final Prepared prepared)
            throws Exception {
        final List<Sample> samples = new ArrayList<>();
        for (int i = 0; i < WARMUP + REPEATS; i++) {
            final Callable<Object> call = prepared.of(i);
            rig.settle();
            rig.forget();
            final long started = System.nanoTime();
            call.call();
            final long took = System.nanoTime() - started;
            final Sample sample = sample(rig, took, Thread.currentThread().getName());
            if (i >= WARMUP) {
                samples.add(sample);
            }
        }
        done.put(name, samples);
    }

    /**
     * Runs a board change of four updates and, once it is in flight at GitHub, the call under
     * measure, which is timed alone; the write is waited for.
     */
    private Sample besideFour(final MeasureRig rig, final Callable<Object> call) throws Exception {
        rig.settle();
        rig.forget();
        final CountDownLatch inFlight = new CountDownLatch(1);
        rig.github.gate(
                request -> {
                    if (request.write()) {
                        inFlight.countDown();
                    }
                });
        final Thread writer =
                new Thread(
                        () -> {
                            try {
                                four(rig, 0).call();
                            } catch (final Exception e) {
                                throw new IllegalStateException(e);
                            }
                        },
                        "measure-writer");
        writer.start();
        if (!inFlight.await(60, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new IllegalStateException("The write never reached GitHub");
        }
        final long started = System.nanoTime();
        call.call();
        final long took = System.nanoTime() - started;
        final Sample sample = sample(rig, took, Thread.currentThread().getName());
        writer.join();
        rig.github.gate(null);
        return sample;
    }

    private static Sample sample(final MeasureRig rig, final long took, final String thread) {
        final Map<String, long[]> phases = new LinkedHashMap<>();
        for (final MeasureTree.Line line : rig.lines()) {
            if (!line.thread().equals(thread)) {
                continue;
            }
            phases.clear();
            final Matcher whole = TOOK.matcher(line.text());
            if (whole.find()) {
                phases.put("call, whole", new long[] {1, Long.parseLong(whole.group(1))});
            }
            final Matcher each = PHASE.matcher(line.text());
            while (each.find()) {
                phases.put(
                        each.group(1),
                        new long[] {Long.parseLong(each.group(2)), Long.parseLong(each.group(3))});
            }
            final Matcher own = OWN.matcher(line.text());
            if (own.find()) {
                phases.put("own work", new long[] {1, Long.parseLong(own.group(1))});
            }
        }
        return new Sample(took / 1e6, phases, rig.spent());
    }

    // ---- the tables ----

    private void table(final List<String> names) {
        report.append("| call | repeats | median ms | min ms | max ms |\n|---|---|---|---|---|\n");
        for (final String name : names) {
            final List<Double> times =
                    done.get(name).stream().map(Sample::millis).sorted().toList();
            report.append(
                    String.format(
                            java.util.Locale.ROOT,
                            "| %s | %d | %.0f | %.0f | %.0f |%n",
                            name,
                            times.size(),
                            median(times),
                            times.getFirst(),
                            times.getLast()));
        }
        report.append("\n");
    }

    private void detail(final String name) {
        final List<Sample> samples = done.get(name);
        report.append("### ").append(name).append("\n\n");
        final Set<String> phases = new TreeSet<>(Comparator.naturalOrder());
        samples.forEach(sample -> phases.addAll(sample.phases().keySet()));
        if (phases.isEmpty()) {
            report.append("This build logs no phases.\n\n");
        } else {
            report.append(
                    "Phases of the call's log line (median over the repeats; a part's time can overlap another's where lanes run side by side):\n\n");
            report.append("| phase | count | median ms |\n|---|---|---|\n");
            for (final String phase : phases) {
                final List<Double> counts =
                        samples.stream()
                                .map(s -> (double) s.phases().getOrDefault(phase, new long[2])[0])
                                .sorted()
                                .toList();
                final List<Double> us =
                        samples.stream()
                                .map(s -> s.phases().getOrDefault(phase, new long[2])[1] / 1000.0)
                                .sorted()
                                .toList();
                report.append(
                        String.format(
                                java.util.Locale.ROOT,
                                "| %s | %.0f | %.1f |%n",
                                phase,
                                median(counts),
                                median(us)));
            }
            report.append("\n");
        }
        final Set<String> kinds = new TreeSet<>();
        samples.forEach(sample -> kinds.addAll(sample.spent().keySet()));
        report.append(
                "Stand-in's own count and summed time per kind of request and helper (median over the repeats, background looks included while the call runs; summed times of requests side by side add up to more than the call):\n\n");
        report.append("| kind | count | summed ms |\n|---|---|---|\n");
        for (final String kind : kinds) {
            final List<Double> counts =
                    samples.stream()
                            .map(s -> (double) s.spent().getOrDefault(kind, new long[2])[0])
                            .sorted()
                            .toList();
            final List<Double> ms =
                    samples.stream()
                            .map(s -> s.spent().getOrDefault(kind, new long[2])[1] / 1e6)
                            .sorted()
                            .toList();
            report.append(
                    String.format(
                            java.util.Locale.ROOT,
                            "| %s | %.0f | %.0f |%n",
                            kind,
                            median(counts),
                            median(ms)));
        }
        report.append("\n");
    }

    private String share(final String alone, final String beside) {
        final double a = median(done.get(alone).stream().map(Sample::millis).sorted().toList());
        final double b = median(done.get(beside).stream().map(Sample::millis).sorted().toList());
        return String.format(
                java.util.Locale.ROOT,
                "%.0f %% (alone %.0f ms, beside %.0f ms)",
                b <= 0 ? 0 : Math.max(0, (b - a) / b * 100),
                a,
                b);
    }

    private static double median(final List<Double> sorted) {
        final int n = sorted.size();
        return n == 0
                ? 0
                : n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static String load() throws IOException {
        return Files.readString(Path.of("/proc/loadavg")).split(" ")[0]
                + ", "
                + Files.readString(Path.of("/proc/loadavg")).split(" ")[1]
                + ", "
                + Files.readString(Path.of("/proc/loadavg")).split(" ")[2];
    }

    // ---- the profile ----

    /**
     * Repeated saves with no time taken by GitHub, the helpers or the pace: the planner's own work.
     */
    private void profile() throws Exception {
        final int saves = Integer.getInteger("measure.profileSaves", 150);
        final MeasureRig rig = new MeasureRig(state.resolve("profile"), 0);
        for (int i = 0; i < 30; i++) {
            text(rig, 40).call();
            four(rig, 0).call();
        }
        rig.settle();
        final Path file = state.resolve("profile.jfr");
        long took;
        try (Recording recording = new Recording()) {
            recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(1));
            recording.start();
            final long started = System.nanoTime();
            for (int i = 0; i < saves; i++) {
                text(rig, 40).call();
                four(rig, 0).call();
            }
            took = System.nanoTime() - started;
            recording.stop();
            recording.dump(file);
        }
        rig.settle();
        final Map<String, Integer> top = new TreeMap<>();
        final Map<String, Integer> cause = new TreeMap<>();
        int total = 0;
        try (RecordingFile events = new RecordingFile(file)) {
            while (events.hasMoreEvents()) {
                final RecordedEvent event = events.readEvent();
                if (event.getStackTrace() == null || event.getStackTrace().getFrames().isEmpty()) {
                    continue;
                }
                final List<RecordedFrame> frames = event.getStackTrace().getFrames();
                final String name = frame(frames.getFirst());
                if (!inCalls(frames)) {
                    continue;
                }
                total++;
                top.merge(name, 1, Integer::sum);
                String own = "no frame of the planner";
                for (final RecordedFrame each : frames) {
                    final String type = each.getMethod().getType().getName();
                    if (type.startsWith("org.fuin.porelo.")
                            && !type.contains("Measure")
                            && !type.contains("StandIn")) {
                        own =
                                type.substring(type.lastIndexOf('.') + 1)
                                        + "."
                                        + each.getMethod().getName();
                        break;
                    }
                }
                cause.merge(own, 1, Integer::sum);
            }
        }
        report.append("## Profile of the planner's own work, no latency\n\n");
        report.append(saves)
                .append(" repeats of a text save and a board change of four updates (")
                .append(saves * 2)
                .append(" calls) after 60 warm-up calls, ")
                .append(String.format(java.util.Locale.ROOT, "%.1f s", took / 1e9))
                .append(" of wall time; ")
                .append(total)
                .append(
                        " execution samples (1 ms period) on stacks that run the stand-in's, the controllers' or the store's code.\n\n");
        shares("Top frame", top, total);
        shares(
                "Innermost frame of the planner (the stand-in's and this test's own excluded)",
                cause,
                total);
    }

    private static boolean inCalls(final List<RecordedFrame> frames) {
        return frames.stream()
                .anyMatch(
                        f ->
                                f.getMethod()
                                        .getType()
                                        .getName()
                                        .startsWith("org.fuin.porelo.planner."));
    }

    private static String frame(final RecordedFrame frame) {
        final String type = frame.getMethod().getType().getName();
        return type + "." + frame.getMethod().getName();
    }

    private void shares(final String title, final Map<String, Integer> counts, final int total) {
        report.append("### ")
                .append(title)
                .append("\n\n| frame | samples | share |\n|---|---|---|\n");
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(15)
                .forEach(
                        e ->
                                report.append(
                                        String.format(
                                                java.util.Locale.ROOT,
                                                "| %s | %d | %.1f %% |%n",
                                                e.getKey(),
                                                e.getValue(),
                                                100.0 * e.getValue() / Math.max(1, total))));
        report.append("\n");
    }
}
