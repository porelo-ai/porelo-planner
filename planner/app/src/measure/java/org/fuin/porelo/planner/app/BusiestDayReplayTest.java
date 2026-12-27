package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.contracts.planner.SaveState;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Replays the writing calls of the planner's busiest day, {@code busiest-day.txt}, over the board
 * of real size and a tracker that takes the times the adapter took that day, and tells for each
 * kind of save how long it waited and how long until it was confirmed. It lies in the source set
 * only the profile {@code measure} compiles and runs ({@code -Pmeasure
 * -Dtest=BusiestDayReplayTest}).
 *
 * <p>Properties: {@code replay.factor} (default 0.05), what every time is multiplied by; {@code
 * replay.runs} (5); {@code replay.walk} (true), whether the write after a create walks the whole
 * board; {@code replay.seed} (1); {@code replay.calls} (all), how many of the calls, from the
 * first; {@code replay.label}, the name of the code measured; {@code replay.hold} (none), the
 * absolute path of a file: after each run the replay waits while it exists, so the machine can be
 * given to other work between two runs. Each run's begin and end are logged in UTC, and after it
 * one line for each call.
 *
 * <p>The times told are the day's: what was measured divided by the factor. A time in which nothing
 * is under way is cut to five seconds.
 */
@Tag("measure")
class BusiestDayReplayTest {

    private static final double FACTOR =
            Double.parseDouble(System.getProperty("replay.factor", "0.05"));
    private static final int RUNS = Integer.getInteger("replay.runs", 5);
    private static final boolean WALK =
            Boolean.parseBoolean(System.getProperty("replay.walk", "true"));
    private static final long SEED = Long.getLong("replay.seed", 1);
    private static final int CALLS = Integer.getInteger("replay.calls", Integer.MAX_VALUE);
    private static final String HOLD = System.getProperty("replay.hold", "");

    /**
     * How long the planner lets a call wait for its turn before it refuses it as busy, in seconds.
     * That wait runs on the machine's clock, so beside shortened times the replay lets it go on.
     */
    private static final int PATIENCE = 60;

    /** The longest time in which nothing is under way. */
    private static final long IDLE = Duration.ofSeconds(5).toNanos();

    /** How many of the issues named last an item is drawn from. */
    private static final int LATELY = 20;

    /** An item's id in a save's reason. */
    private static final java.util.regex.Pattern ITEM =
            java.util.regex.Pattern.compile("[a-z-]+#\\d+");

    /** Someone who changed an issue on GitHub itself. */
    private static final int OUTSIDE = -1;

    @TempDir Path state;

    /** What became of one call, its times in nanoseconds of the day. */
    private static final class Outcome {
        final int at;
        final BusiestDay.Kind kind;
        final String writes;
        long sent;
        long ended;
        boolean late;
        volatile String answer = "";
        @Nullable String save;
        Set<String> changed = Set.of();
        volatile List<String> items = List.of();
        long begun = -1;
        long inLine;
        int writing;
        int reading;

        Outcome(final int at, final BusiestDay.Kind kind) {
            this.at = at;
            this.kind = kind;
            this.writes = kind.word();
        }

        boolean saved() {
            return answer.equals("saved");
        }

        boolean busy() {
            return answer.startsWith("refused") && answer.endsWith("Busy");
        }

        /** Whether the planner answered it with a save or a refusal, at once or in the outbox. */
        boolean answered() {
            return saved() || answer.startsWith("refused") || answer.startsWith("held");
        }

        long waited() {
            return (begun < 0 ? ended : begun) - sent;
        }

        long confirmed() {
            return ended - sent;
        }
    }

    /** One write of an issue at the tracker. */
    private record Written(String item, long at, int by) {}

    /** What one run told, by the name of the figure. */
    private record Run(
            Map<String, Double> figures,
            Map<String, Integer> answers,
            List<String> causes,
            List<String> calls) {}

    @Test
    @Timeout(value = 12, unit = TimeUnit.HOURS)
    void replay() throws Exception {
        final BusiestDay whole = BusiestDay.shipped();
        final BusiestDay load =
                new BusiestDay(
                        whole.calls().subList(0, Math.min(CALLS, whole.calls().size())),
                        whole.times());
        final List<Run> runs = new ArrayList<>();
        final List<String> lines = new ArrayList<>();
        for (int at = 0; at < RUNS; at++) {
            final String loadBefore = load();
            said("Run " + (at + 1) + " of " + RUNS + " began at " + Instant.now());
            final long started = System.nanoTime();
            final Run run = new Replay(state.resolve("run-" + at), load).run();
            final double took = (System.nanoTime() - started) / 1e9;
            said("Run " + (at + 1) + " of " + RUNS + " ended at " + Instant.now());
            for (final String call : run.calls()) {
                said("Run " + (at + 1) + " " + call);
            }
            runs.add(run);
            lines.add(
                    String.format(
                            Locale.ROOT,
                            "| %d | %.1f | %.1f | %.1f | %.1f | %.0f | %s | %s |%n",
                            at + 1,
                            run.figures().get("all|waited, median s"),
                            run.figures().get("all|waited, 95 % s"),
                            run.figures().get("all|confirmed, median s"),
                            run.figures().get("all|confirmed, 95 % s"),
                            took,
                            loadBefore,
                            load()));
            // After each run, so one stopped early has told what it measured so far.
            said(report(load, runs, lines));
            if (!HOLD.isEmpty()) {
                RunHold.await(
                        Path.of(HOLD),
                        () -> Thread.sleep(Duration.ofSeconds(1)),
                        BusiestDayReplayTest::said);
            }
        }
    }

    private static void said(final String line) {
        System.out.println(line);
    }

    // ---- one run ----

    private static final class Replay {

        private final BusiestDay load;
        private final MeasureRig rig;
        private final AtomicInteger underWay = new AtomicInteger();

        /** The planner's id of each item of the load, once it is there. */
        private final Map<String, CompletableFuture<String>> ids = new ConcurrentHashMap<>();

        private final List<Outcome> outcomes = new ArrayList<>();
        private final Map<Thread, List<Outcome>> threads = new ConcurrentHashMap<>();
        private final List<Written> outside = new ArrayList<>();
        private @Nullable PacedTracker paced;

        Replay(final Path state, final BusiestDay load) {
            this.load = load;
            final Random helpers = new Random(SEED);
            rig =
                    new MeasureRig(
                            state,
                            FACTOR,
                            0,
                            new MeasureRig.Tracking() {
                                @Override
                                public IssueTracker tracker(
                                        final StandInTracker held, final RealClock clock) {
                                    // As the adapter answers: a new issue is read by name after.
                                    held.leaveMadeOut();
                                    final PacedTracker made =
                                            new PacedTracker(
                                                    held, clock, clock::planned, load, SEED, WALK);
                                    paced = made;
                                    return made;
                                }

                                @Override
                                public Duration token() {
                                    return drawn("token");
                                }

                                @Override
                                public Duration files() {
                                    return drawn("files");
                                }

                                private synchronized Duration drawn(final String what) {
                                    return Duration.ofMillis(load.time(what).drawn(helpers));
                                }
                            });
        }

        Run run() throws Exception {
            final List<Asked> asked = asked();
            rig.forget();
            tracker().take();
            final ExecutorService calls = Executors.newCachedThreadPool();
            try {
                long due = rig.clock.planned();
                long previous = 0;
                for (int at = 0; at < asked.size(); at++) {
                    final Asked each = asked.get(at);
                    final long arrives = Duration.ofMillis(each.call().at()).toNanos();
                    due = waited(due + arrives - previous);
                    previous = arrives;
                    final Outcome outcome = new Outcome(at, each.call().kind());
                    outcomes.add(outcome);
                    underWay.incrementAndGet();
                    final long sent = due;
                    calls.execute(() -> called(each, outcome, sent));
                }
                calls.shutdown();
                if (!calls.awaitTermination(1, TimeUnit.HOURS)) {
                    throw new IllegalStateException("The calls did not end within an hour");
                }
                return told();
            } finally {
                calls.shutdownNow();
                rig.close();
            }
        }

        private PacedTracker tracker() {
            return java.util.Objects.requireNonNull(paced, "paced");
        }

        /** Waits until a time; with nothing under way the rest beyond the longest idle is cut. */
        private long waited(final long until) throws InterruptedException {
            long due = until;
            while (true) {
                final long now = rig.clock.planned();
                if (underWay.get() == 0) {
                    due = Math.min(due, now + IDLE);
                }
                if (now >= due) {
                    return due;
                }
                final long real = (long) ((due - now) * FACTOR);
                Thread.sleep(Duration.ofNanos(Math.min(real, 2_000_000)));
            }
        }

        // ---- what is asked ----

        /** One call with the items it names, as the load's, and what it draws. */
        private record Asked(BusiestDay.Call call, List<String> items, String beside) {}

        /** Draws what the load does not hold, the same in every run, by the rules it names. */
        private List<Asked> asked() {
            final Random random = new Random(SEED);
            final List<String> named = new ArrayList<>();
            final List<String> stories = new ArrayList<>();
            final AtomicInteger unnamed = new AtomicInteger();
            final List<Asked> all = new ArrayList<>();
            int free = 0;
            for (final BusiestDay.Call call : load.calls()) {
                final boolean story =
                        Set.of(
                                        BusiestDay.Kind.MEMBERS,
                                        BusiestDay.Kind.PRIORITY,
                                        BusiestDay.Kind.STORY)
                                .contains(call.kind());
                final List<String> lately = story ? stories : named;
                final List<String> items = new ArrayList<>();
                String beside = "";
                if (!call.item().isEmpty()) {
                    items.add(call.item());
                } else if (!Set.of(
                                BusiestDay.Kind.ISSUE,
                                BusiestDay.Kind.STORY,
                                BusiestDay.Kind.DROP,
                                BusiestDay.Kind.RESEND)
                        .contains(call.kind())) {
                    items.addAll(
                            drawn(lately, Math.max(1, call.count()), random, unnamed, story, ""));
                }
                if (call.kind() == BusiestDay.Kind.BLOCKERS) {
                    beside = drawn(named, 1, random, unnamed, false, items.getFirst()).getFirst();
                }
                if (Set.of(BusiestDay.Kind.STORY, BusiestDay.Kind.MEMBERS).contains(call.kind())) {
                    beside = "F" + ++free;
                }
                all.add(new Asked(call, List.copyOf(items), beside));
                for (final String item : items) {
                    if (item.startsWith(story ? "s" : "i")) {
                        lately.remove(item);
                        lately.add(item);
                    }
                }
            }
            placed(all);
            return all;
        }

        private static List<String> drawn(
                final List<String> lately,
                final int count,
                final Random random,
                final AtomicInteger unnamed,
                final boolean story,
                final String but) {
            final List<String> from =
                    new ArrayList<>(
                            lately.subList(
                                    Math.max(0, lately.size() - Math.max(LATELY, count)),
                                    lately.size()));
            from.remove(but);
            final List<String> drawn = new ArrayList<>();
            while (drawn.size() < count) {
                drawn.add(
                        from.isEmpty()
                                ? (story ? "S" : "I") + unnamed.incrementAndGet()
                                : from.remove(random.nextInt(from.size())));
            }
            return drawn;
        }

        /** Gives each item no call makes a place on the board: an issue in a story of its own. */
        private void placed(final List<Asked> all) {
            final List<String> issues = new ArrayList<>();
            for (int place = 0; place < 5; place++) {
                for (int story = 3; story <= 300; story++) {
                    issues.add(rig.tracker.childrenOf(StandInBoard.story(story)).get(place));
                }
            }
            int issue = 0;
            int story = 10;
            for (final Asked each : all) {
                final Set<String> names = new LinkedHashSet<>(each.items());
                if (!each.beside().isEmpty()) {
                    names.add(each.beside());
                }
                for (final String name : names) {
                    if (ids.containsKey(name)) {
                        continue;
                    }
                    final CompletableFuture<String> id = new CompletableFuture<>();
                    ids.put(name, id);
                    if (each.call().makes() && name.equals(each.call().item())) {
                        continue;
                    }
                    id.complete(
                            switch (name.charAt(0)) {
                                case 's', 'S' -> StandInBoard.story(story++);
                                case 'F' -> StandInBoard.free(Integer.parseInt(name.substring(1)));
                                default -> issues.get(issue++);
                            });
                }
            }
        }

        // ---- a call ----

        private void called(final Asked asked, final Outcome outcome, final long due) {
            try {
                outcome.sent = due;
                final List<String> items = new ArrayList<>();
                final boolean makes = asked.call().makes();
                for (final String item : makes ? List.<String>of() : asked.items()) {
                    final CompletableFuture<String> id = ids.get(item);
                    if (!id.isDone()) {
                        // Its caller could not know the id yet: it is sent once it does.
                        outcome.late = true;
                    }
                    items.add(id.get());
                }
                outcome.items = List.copyOf(items);
                final String beside = asked.beside().isEmpty() ? "" : ids.get(asked.beside()).get();
                if (outcome.late) {
                    outcome.sent = rig.clock.planned();
                }
                threads.put(Thread.currentThread(), bound(outcome));
                if (outcome.at % 100 == 50 && !items.isEmpty()) {
                    changedOutside(items.getFirst(), outcome.at);
                }
                send(asked.call(), outcome, items, beside);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                outcome.answer = "interrupted";
            } catch (final Exception e) {
                outcome.answer = "failed: " + e.getClass().getSimpleName() + " " + e.getMessage();
            } finally {
                outcome.ended = rig.clock.planned();
                if (asked.call().makes()) {
                    // A refused create made nothing: the calls on it go to one item no other names.
                    ids.get(asked.call().item())
                            .complete(
                                    asked.call().kind() == BusiestDay.Kind.STORY
                                            ? StandInBoard.story(299)
                                            : rig.tracker
                                                    .childrenOf(StandInBoard.story(298))
                                                    .getFirst());
                }
                underWay.decrementAndGet();
            }
        }

        /** The calls a pooled thread served, the last being the one it serves. */
        private List<Outcome> bound(final Outcome outcome) {
            final List<Outcome> served =
                    threads.computeIfAbsent(
                            Thread.currentThread(),
                            thread -> java.util.Collections.synchronizedList(new ArrayList<>()));
            served.add(outcome);
            return served;
        }

        /** A person changes the issue's title on GitHub while the call waits. */
        private void changedOutside(final String item, final int at) {
            final long after = new Random(SEED + at).nextLong(Duration.ofSeconds(5).toNanos());
            Thread.ofVirtual()
                    .start(
                            () -> {
                                rig.clock.pass(Duration.ofNanos(after));
                                synchronized (outside) {
                                    rig.tracker.personEdits(item, "title", item);
                                    outside.add(new Written(item, rig.clock.planned(), OUTSIDE));
                                }
                            });
        }

        private void send(
                final BusiestDay.Call call,
                final Outcome outcome,
                final List<String> items,
                final String beside)
                throws Exception {
            final int n = outcome.at + 1;
            final ObjectNode body = MeasureRig.JSON.createObjectNode();
            switch (call.kind()) {
                case TEXT -> {
                    body.put("title", "Text " + n).put("whatMustBeTrue", "It works " + n + ".");
                    one(outcome, "PUT", "/issues/{id}/text", items.getFirst(), body);
                }
                case FIELDS -> {
                    body.put("estimateMinutes", n);
                    one(outcome, "PUT", "/issues/{id}/fields", items.getFirst(), body);
                }
                case BLOCKERS -> {
                    body.putArray("blockedBy").add(beside);
                    one(outcome, "PUT", "/issues/{id}/blockedBy", items.getFirst(), body);
                }
                case ISSUE -> {
                    body.put("repository", "example-app").put("title", "Made " + n);
                    body.put("mustBeTrue", "It works.").put("size", "S").putObject("seen");
                    made(call, outcome, "/issues", body);
                }
                case STORY -> {
                    body.putObject("story")
                            .put("title", "Story " + n)
                            .put("gain", "People find them.")
                            .put("test", "Try one.")
                            .put("priority", "High");
                    body.putArray("existing").add(beside);
                    body.set("seen", MeasureRig.JSON.readTree(rig.seen(List.of(beside))));
                    made(call, outcome, "/stories", body);
                }
                case MEMBERS -> {
                    final String story = items.getFirst();
                    final List<String> members = new ArrayList<>(members(story));
                    members.add(beside);
                    final ObjectNode list = body;
                    members.forEach(list.putArray("issues")::add);
                    members.add(story);
                    body.set("seen", MeasureRig.JSON.readTree(rig.seen(members)));
                    answered(
                            outcome,
                            rig.answered(
                                    "PUT",
                                    "/stories/{id}/issues",
                                    List.of(story),
                                    body.toString()));
                }
                case PRIORITY -> {
                    body.put("priority", n % 2 == 0 ? "High" : "Low");
                    one(outcome, "PUT", "/stories/{id}/priority", items.getFirst(), body);
                }
                case MANY -> {
                    for (final String item : items) {
                        body.withArray("issues")
                                .addObject()
                                .put("issue", item)
                                .put("size", n % 2 == 0 ? "L" : "S");
                    }
                    answered(outcome, rig.answered("PUT", "/fields", List.of(), body.toString()));
                }
                case STATES -> {
                    moved(items, body);
                    queued(outcome, rig.answered("POST", "/states", List.of(), body.toString()));
                }
                case MOVES -> {
                    moved(items, body);
                    final MockHttpServletResponse preview =
                            rig.answered("POST", "/moves/preview", List.of(), body.toString());
                    queued(
                            outcome,
                            rig.answered(
                                    "POST",
                                    "/moves",
                                    List.of(),
                                    Previewed.moves(
                                            body.toString(), preview.getContentAsString())));
                }
                case DROP, RESEND -> {
                    final var held = rig.projects.tracker().held(StandInBoard.PROJECT).groups();
                    final String save =
                            held.stream()
                                    .map(CommandOutbox.Group::id)
                                    .filter(
                                            id ->
                                                    SaveState.StateWords.HELD.equals(
                                                            rig.saves
                                                                    .state(StandInBoard.PROJECT, id)
                                                                    .state()))
                                    .findFirst()
                                    .orElse("");
                    if (save.isEmpty()) {
                        outcome.answer = "no held save";
                        return;
                    }
                    final boolean drop = call.kind() == BusiestDay.Kind.DROP;
                    answered(
                            outcome,
                            rig.answered(
                                    drop ? "DELETE" : "POST",
                                    drop ? "/saves/{id}" : "/saves/{id}/resend",
                                    List.of(save),
                                    ""));
                }
            }
        }

        private Board board() {
            return rig.projects.store(StandInBoard.PROJECT).board();
        }

        private Collection<String> members(final String story) {
            return board().stories().stream()
                    .filter(each -> each.id().equals(story))
                    .findFirst()
                    .orElseThrow()
                    .issues();
        }

        private void moved(final List<String> items, final ObjectNode body) {
            final Board board = board();
            for (final String item : items) {
                final boolean back = !board.issue(item).orElseThrow().state().equals("Backlog");
                body.withArray("moves")
                        .addObject()
                        .put("issue", item)
                        .put("to", back ? "Backlog" : "Analyzed");
            }
        }

        private void one(
                final Outcome outcome,
                final String method,
                final String path,
                final String item,
                final ObjectNode body)
                throws Exception {
            body.set("seen", MeasureRig.JSON.readTree(rig.seen(List.of(item))));
            answered(outcome, rig.answered(method, path, List.of(item), body.toString()));
        }

        private void made(
                final BusiestDay.Call call,
                final Outcome outcome,
                final String path,
                final ObjectNode body)
                throws Exception {
            final MockHttpServletResponse answer =
                    rig.answered("POST", path, List.of(), body.toString());
            answered(outcome, answer);
            if (call.makes() && outcome.saved()) {
                ids.get(call.item())
                        .complete(
                                MeasureRig.JSON
                                        .readTree(answer.getContentAsString())
                                        .path("id")
                                        .asString());
            }
        }

        private void answered(final Outcome outcome, final MockHttpServletResponse answer)
                throws Exception {
            if (answer.getStatus() / 100 == 2) {
                outcome.answer = "saved";
                return;
            }
            final JsonNode problem = MeasureRig.JSON.readTree(answer.getContentAsString());
            final Set<String> changed = new LinkedHashSet<>();
            problem.findValues("changed")
                    .forEach(list -> list.forEach(id -> changed.add(id.asString())));
            outcome.changed = changed;
            outcome.answer =
                    "refused " + answer.getStatus() + " " + problem.path("title").asString("");
        }

        /** Follows a queued save to its end in the outbox, which is when it is confirmed. */
        private void queued(final Outcome outcome, final MockHttpServletResponse answer)
                throws Exception {
            answered(outcome, answer);
            if (!outcome.saved()) {
                return;
            }
            final JsonNode told = MeasureRig.JSON.readTree(answer.getContentAsString());
            final String save = told.path("save").asString("");
            if (save.isEmpty()) {
                outcome.answer = "nothing queued";
                return;
            }
            outcome.save = save;
            while (true) {
                if (rig.projects.tracker().held(StandInBoard.PROJECT).working(save).isEmpty()) {
                    final SaveState now = rig.saves.state(StandInBoard.PROJECT, save);
                    if (SaveState.StateWords.SAVED.equals(now.state())) {
                        return;
                    }
                    if (SaveState.StateWords.HELD.equals(now.state())) {
                        final String reason = String.valueOf(now.reason());
                        outcome.changed =
                                ITEM.matcher(reason)
                                        .results()
                                        .map(java.util.regex.MatchResult::group)
                                        .collect(java.util.stream.Collectors.toSet());
                        // Without the item, so one kind of end is counted as one.
                        outcome.answer = "held: " + ITEM.matcher(reason).replaceAll("an item");
                        return;
                    }
                }
                Thread.sleep(5);
            }
        }

        // ---- what it told ----

        private Run told() {
            final List<PacedTracker.Made> made = tracker().take();
            final List<Written> writes = new ArrayList<>(outside);
            final Map<Thread, List<PacedTracker.Made>> before = new HashMap<>();
            int nobody = 0;
            for (final PacedTracker.Made each : made) {
                final Outcome by = by(each);
                if (by == null && !each.write()) {
                    // The worker's read before it writes: the write after it says whose it is.
                    before.computeIfAbsent(each.thread(), thread -> new ArrayList<>()).add(each);
                    continue;
                }
                if (by == null) {
                    nobody++;
                    continue;
                }
                final List<PacedTracker.Made> all = new ArrayList<>();
                final List<PacedTracker.Made> ahead = before.remove(each.thread());
                if (ahead != null) {
                    all.addAll(ahead);
                }
                all.add(each);
                for (final PacedTracker.Made one : all) {
                    by.inLine += one.begun() - one.asked();
                    if (one.write()) {
                        one.items().forEach(i -> writes.add(new Written(i, one.ended(), by.at)));
                    } else {
                        by.reading++;
                    }
                }
                if (each.write()) {
                    // A call of several saves began for each of them.
                    for (final Outcome of : all(each, by)) {
                        of.writing++;
                        of.begun = of.begun < 0 ? each.begun() : of.begun;
                    }
                }
            }
            nobody += before.values().stream().mapToInt(List::size).sum();
            final Map<String, Double> figures = new TreeMap<>();
            figures(figures, "all", outcomes);
            for (final BusiestDay.Kind kind : BusiestDay.Kind.values()) {
                figures(
                        figures,
                        kind.word(),
                        outcomes.stream().filter(each -> each.kind == kind).toList());
            }
            final long first = outcomes.getFirst().sent;
            final long last = outcomes.stream().mapToLong(each -> each.ended).max().orElse(first);
            figures.put("run|length s", (last - first) / 1e9);
            figures.put("run|calls to the adapter of no save", (double) nobody);
            figures.put(
                    "run|calls of several saves",
                    (double) made.stream().filter(Replay::shared).count());
            figures.put(
                    "run|calls of several saves past their time",
                    (double) tracker().sharedPastTheirTime());
            figures.put(
                    "run|calls sent late, their item not made yet",
                    (double) outcomes.stream().filter(each -> each.late).count());
            final Map<String, Integer> answers = new TreeMap<>();
            outcomes.forEach(
                    each -> answers.merge(each.writes + ": " + each.answer, 1, Integer::sum));
            final List<String> calls =
                    outcomes.stream()
                            .map(
                                    each ->
                                            String.format(
                                                    Locale.ROOT,
                                                    "call %d %s waited %.1f s, ended after %.1f s: %s",
                                                    each.at + 1,
                                                    each.writes,
                                                    each.waited() / 1e9,
                                                    each.confirmed() / 1e9,
                                                    each.answer))
                            .toList();
            return new Run(figures, answers, causes(writes), calls);
        }

        /**
         * Every call a write was made for: the one it is told by, and of a call of several saves,
         * whose others wrote on no thread of their own, each that waited then with an item of it.
         */
        private List<Outcome> all(final PacedTracker.Made write, final Outcome by) {
            if (!shared(write)) {
                return List.of(by);
            }
            final Set<Outcome> found = new java.util.LinkedHashSet<>(List.of(by));
            for (final Outcome each : outcomes) {
                if (each.save != null && write.batches().contains(each.save)) {
                    found.add(each);
                }
            }
            final Set<String> left = new java.util.HashSet<>(write.items());
            found.forEach(each -> each.items.forEach(left::remove));
            for (final Outcome each : outcomes) {
                if (each.begun < 0
                        && each.sent <= write.begun()
                        && each.ended >= write.ended()
                        && each.items.stream().anyMatch(left::contains)
                        && found.add(each)) {
                    each.items.forEach(left::remove);
                }
            }
            return List.copyOf(found);
        }

        /** Whether a write holds the batches of several saves, which name their place in it. */
        private static boolean shared(final PacedTracker.Made write) {
            return write.batches().startsWith("1/") && write.batches().contains("+2/");
        }

        /** The call a call to the adapter was made for, or null when only the next write tells. */
        private @Nullable Outcome by(final PacedTracker.Made each) {
            if (!each.batches().isEmpty()) {
                for (final Outcome outcome : outcomes) {
                    if (outcome.save != null && each.batches().contains(outcome.save)) {
                        return outcome;
                    }
                }
            }
            final List<Outcome> served = threads.get(each.thread());
            if (served == null) {
                return null;
            }
            return served.stream()
                    .filter(one -> one.sent <= each.asked() && each.ended() <= one.ended)
                    .findFirst()
                    .orElse(null);
        }

        /** Who changed what a refused call had seen: the last write of it before the refusal. */
        private List<String> causes(final List<Written> writes) {
            final List<String> causes = new ArrayList<>();
            for (final Outcome refused : outcomes) {
                if (!refused.answer.contains("hanged")) {
                    continue;
                }
                final Written cause =
                        writes.stream()
                                .filter(each -> refused.changed.contains(each.item()))
                                .filter(each -> each.by() != refused.at)
                                .filter(each -> each.at() <= refused.ended)
                                .max(java.util.Comparator.comparingLong(Written::at))
                                .orElse(null);
                causes.add(
                        "call "
                                + (refused.at + 1)
                                + " ("
                                + refused.writes
                                + ") by "
                                + (cause == null
                                        ? "no write this run knows"
                                        : cause.by() == OUTSIDE
                                                ? "a change on GitHub itself"
                                                : "call "
                                                        + (cause.by() + 1)
                                                        + " ("
                                                        + outcomes.get(cause.by()).writes
                                                        + ")"));
            }
            return causes;
        }
    }

    // ---- figures ----

    private static void figures(
            final Map<String, Double> into, final String of, final List<Outcome> outcomes) {
        final List<Outcome> saved = outcomes.stream().filter(Outcome::saved).toList();
        into.put(of + "|calls", (double) outcomes.size());
        into.put(of + "|saved", (double) saved.size());
        into.put(
                of + "|refused as changed",
                (double) outcomes.stream().filter(each -> each.answer.contains("hanged")).count());
        into.put(of + "|refused as busy", (double) outcomes.stream().filter(Outcome::busy).count());
        into.put(
                of + OVER,
                (double)
                        outcomes.stream()
                                .filter(Outcome::answered)
                                .filter(each -> each.waited() / 1e9 > PATIENCE)
                                .count());
        final List<Double> least =
                outcomes.stream()
                        .filter(each -> each.saved() || each.busy())
                        .map(each -> each.waited() / 1e9)
                        .sorted()
                        .toList();
        if (!least.isEmpty()) {
            into.put(of + "|waited, 95 %, at least s", at(least, .95));
            into.put(of + "|waited, 99 %, at least s", at(least, .99));
            into.put(of + "|waited longest, at least s", least.getLast());
        }
        if (saved.isEmpty()) {
            return;
        }
        final List<Double> waited =
                saved.stream().map(each -> each.waited() / 1e9).sorted().toList();
        final List<Double> confirmed =
                saved.stream().map(each -> each.confirmed() / 1e9).sorted().toList();
        into.put(of + "|waited, median s", at(waited, .5));
        into.put(of + "|waited, 95 % s", at(waited, .95));
        into.put(of + "|waited, 99 % s", at(waited, .99));
        into.put(of + "|waited longest s", waited.getLast());
        into.put(of + "|confirmed, median s", at(confirmed, .5));
        into.put(of + "|confirmed, 95 % s", at(confirmed, .95));
        into.put(of + "|confirmed, 99 % s", at(confirmed, .99));
        final double sum = confirmed.stream().mapToDouble(each -> each).sum();
        into.put(
                of + "|share of waiting %",
                100 * waited.stream().mapToDouble(each -> each).sum() / sum);
        into.put(
                of + "|of it in the adapter's line %",
                100 * saved.stream().mapToDouble(each -> each.inLine / 1e9).sum() / sum);
        into.put(
                of + "|adapter calls per save",
                saved.stream().mapToInt(each -> each.writing + each.reading).average().orElse(0));
        into.put(
                of + "|writes per save",
                saved.stream().mapToInt(each -> each.writing).average().orElse(0));
        into.put(
                of + "|reads per save",
                saved.stream().mapToInt(each -> each.reading).average().orElse(0));
    }

    /** The figure of the calls that waited longer than the planner lets a call wait. */
    private static final String OVER = "|waited longer than " + PATIENCE + " s, saved or refused";

    private static double at(final List<Double> sorted, final double share) {
        return sorted.get(Math.max(0, (int) Math.ceil(share * sorted.size()) - 1));
    }

    private static String report(
            final BusiestDay load, final List<Run> runs, final List<String> lines) {
        final StringBuilder out = new StringBuilder("\n# The busiest day replayed\n\n");
        out.append("- Code: ").append(System.getProperty("replay.label", "not named")).append("\n");
        out.append("- Factor of every time: ").append(FACTOR).append(", seed ").append(SEED);
        out.append(", walk after a create ").append(WALK ? "on" : "off").append("\n");
        out.append("- Calls: ").append(load.calls().size());
        out.append(", runs: ").append(runs.size()).append("\n");
        out.append("- Processors: ").append(Runtime.getRuntime().availableProcessors());
        out.append("\n");
        out.append("- Each figure: the median of the runs, and their lowest and highest\n\n");
        out.append(
                "| run | waited, median s | waited, 95 % s | confirmed, median s | confirmed, 95 % s");
        out.append(" | took s | machine load before (1, 5, 15 minutes) | and after |\n");
        out.append("|---".repeat(8)).append("|\n");
        lines.forEach(out::append);
        out.append("\n");
        final List<String> columns =
                new ArrayList<>(
                        List.of(
                                "calls",
                                "saved",
                                "refused as changed",
                                "refused as busy",
                                OVER.substring(1),
                                "waited, median s",
                                "waited, 95 % s",
                                "waited, 99 % s",
                                "waited longest s",
                                "confirmed, median s",
                                "confirmed, 95 % s",
                                "confirmed, 99 % s",
                                "share of waiting %",
                                "of it in the adapter's line %",
                                "adapter calls per save",
                                "writes per save",
                                "reads per save"));
        if (runs.stream().anyMatch(run -> run.figures().get("all|refused as busy") > 0)) {
            // A refused call would have waited longer still, so without it the waits look shorter.
            columns.addAll(
                    columns.indexOf("waited longest s") + 1,
                    List.of(
                            "waited, 95 %, at least s",
                            "waited, 99 %, at least s", "waited longest, at least s"));
        }
        final List<String> rows = new ArrayList<>(List.of("all"));
        for (final BusiestDay.Kind kind : BusiestDay.Kind.values()) {
            rows.add(kind.word());
        }
        out.append("| figure | ").append(String.join(" | ", rows)).append(" |\n");
        out.append("|---".repeat(rows.size() + 1)).append("|\n");
        for (final String column : columns) {
            out.append("| ").append(column);
            for (final String row : rows) {
                out.append(" | ").append(spread(runs, row + "|" + column));
            }
            out.append(" |\n");
        }
        out.append("\n");
        for (final String figure :
                List.of(
                        "length s",
                        "calls to the adapter of no save",
                        "calls of several saves",
                        "calls of several saves past their time",
                        "calls sent late, their item not made yet")) {
            out.append("- ").append(figure).append(": ");
            out.append(spread(runs, "run|" + figure)).append("\n");
        }
        final Map<String, List<Integer>> answers = new TreeMap<>();
        runs.forEach(
                run ->
                        run.answers()
                                .forEach(
                                        (answer, count) ->
                                                answers.computeIfAbsent(
                                                                answer, key -> new ArrayList<>())
                                                        .add(count)));
        out.append("\nHow the calls ended, one number for each run that had such an end:\n\n");
        answers.forEach(
                (answer, counts) ->
                        out.append("- ").append(answer).append(" ").append(counts).append("\n"));
        out.append(
                "\nWhich save of the same run refused one as changed, and in how many runs:\n\n");
        final Map<String, Integer> causes = new LinkedHashMap<>();
        runs.forEach(run -> run.causes().forEach(each -> causes.merge(each, 1, Integer::sum)));
        causes.forEach(
                (cause, count) ->
                        out.append("- ").append(cause).append(": ").append(count).append("\n"));
        return out.toString();
    }

    private static String spread(final List<Run> runs, final String figure) {
        final List<Double> values =
                runs.stream()
                        .map(run -> run.figures().get(figure))
                        .filter(java.util.Objects::nonNull)
                        .sorted()
                        .toList();
        if (values.isEmpty()) {
            return "-";
        }
        final String middle = number(values.get(values.size() / 2));
        final String low = number(values.getFirst());
        final String high = number(values.getLast());
        return low.equals(high) ? middle : middle + " (" + low + " to " + high + ")";
    }

    private static String number(final double value) {
        return value == Math.rint(value)
                ? String.valueOf((long) value)
                : String.format(Locale.ROOT, "%.1f", value);
    }

    private static String load() throws IOException {
        return String.join(
                ", ", List.of(Files.readString(Path.of("/proc/loadavg")).split(" ")).subList(0, 3));
    }
}
