package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.command.Members;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.IssueId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.planner.core.ResultTaking;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Many saves of every kind sent at once over HTTP, through the planner as production wires it: what
 * the table of saves, the worker, the keys and the board's turns promise together. The tracker's
 * stand-in tells what stands, in the order written; over a local directory its files tell it.
 *
 * <p>What is sent is drawn from a seed, which every failure names; {@code -Dsaves.seeds=1,2,3} runs
 * others than the build's one. Nothing is judged by a clock: turns are counted by the stand-in, and
 * each wait is for an event.
 */
class ManySavesAtOnceTest {

    /** The seed of a build's run. */
    private static final String SEED = "4711";

    /** How long one event is waited for at most; reached only by a planner that hangs. */
    private static final long LONGEST_SECONDS = 120;

    private static final int CALLERS = 60;

    private static final int SAVES_EACH = 3;

    /** The eight stories whose forty issues are saved, and the one a task hands a result for. */
    private static final int FIRST_STORY = 11;

    private static final int STORIES = 8;

    private static final int RESULT_STORY = 41;

    @TempDir Path state;

    private final List<String> journal = Collections.synchronizedList(new ArrayList<>());

    /** How often each save was refused before it ended. */
    private final Map<Save, Integer> refusals = new ConcurrentHashMap<>();

    static LongStream seeds() {
        return Arrays.stream(System.getProperty("saves.seeds", SEED).split(","))
                .mapToLong(each -> Long.parseLong(each.strip()));
    }

    /** The kinds of calls, each written so that what stands tells which call wrote it. */
    private enum Kind {
        TEXT,
        ESTIMATE,
        STATE,
        STAGES,
        PRIORITY,
        WORKER,
        COMMENT,
        BLOCKER,
        NEW_ISSUE,
        STORY_LIST
    }

    /** What becomes of a call's answer. */
    private enum Fate {
        /** It reaches its caller. */
        READ,
        /** It is lost: the caller looks its save up by its key, then sends it again. */
        LOST,
        /** The caller sends the save twice at once and looks it up by its key. */
        TWICE
    }

    /** How a save ended for its caller. */
    private enum End {
        STANDS,
        REFUSED,
        /** The planner cannot tell, as after a failure of the tracker. */
        UNTOLD
    }

    /**
     * One save to make.
     *
     * @param number its number, unique in the run
     * @param item the issue or story it is on
     * @param value what it sets, which no other save of its kind sets on that item
     */
    private record Save(int number, Kind kind, String item, String value, Fate fate) {

        /** Whether a command that stands is this save's. */
        boolean wrote(final StandInTracker.Written each) {
            if (kind != Kind.NEW_ISSUE && !each.item().equals(item)) {
                return false;
            }
            return switch (each.command()) {
                case Command.SetTitle set -> kind == Kind.TEXT && set.title().equals(value);
                case Command.SetField set ->
                        switch (kind) {
                            case ESTIMATE ->
                                    set.field().value().equals(FieldNames.ESTIMATE)
                                            && set.value() instanceof FieldValue.Number number
                                            && number.value().intValueExact()
                                                    == Integer.parseInt(value);
                            case PRIORITY ->
                                    set.field().value().equals(FieldNames.PRIORITY)
                                            && new FieldValue.Option(value).equals(set.value());
                            case WORKER ->
                                    set.field().value().equals(FieldNames.WORKER)
                                            && new FieldValue.Option(value).equals(set.value());
                            default -> false;
                        };
                case Command.MoveTo move ->
                        (kind == Kind.STATE || kind == Kind.STAGES) && move.column().equals(value);
                case Command.AddComment add -> kind == Kind.COMMENT && add.text().contains(value);
                case Command.SetBlockers set ->
                        kind == Kind.BLOCKER && named(set.blockedBy()).contains(value);
                case Command.CreateIssue create ->
                        kind == Kind.NEW_ISSUE && create.title().equals(value);
                case Command.SetChildren ignored ->
                        kind == Kind.STORY_LIST && each.changed().contains(value);
                default -> false;
            };
        }

        private static List<String> named(final Members<IssueId> members) {
            final List<IssueId> all =
                    switch (members) {
                        case Members.Exactly<IssueId> exactly -> exactly.all();
                        case Members.Changed<IssueId> changed -> changed.added();
                    };
            return all.stream()
                    .filter(IssueRef.class::isInstance)
                    .map(each -> StandInTracker.idOf(((IssueRef) each).value()))
                    .toList();
        }
    }

    /** A call as it is sent, the same each time it is sent again. */
    private record Sent(String method, String path, List<String> ids, String body) {}

    @FunctionalInterface
    private interface Step {
        void run() throws Exception;
    }

    /** Runs a test's steps over a planner of their own; a failure names the seed and what ran. */
    private void run(final long seed, final Function<ManySavesRig, Step> steps) {
        run(seed, ManySavesRig::new, steps);
    }

    private void run(
            final long seed,
            final Function<Path, ManySavesRig> opened,
            final Function<ManySavesRig, Step> steps) {
        try (ManySavesRig rig = opened.apply(state.resolve("seed" + seed))) {
            try {
                steps.apply(rig).run();
            } catch (final Throwable failed) {
                final List<String> stands =
                        rig.tracker.written().stream()
                                .map(each -> each.call() + " " + each.item() + " " + each.command())
                                .toList();
                throw new AssertionError(
                        "Seed "
                                + seed
                                + ": "
                                + failed.getMessage()
                                + "\nWhat the callers did:\n"
                                + String.join("\n", List.copyOf(journal))
                                + "\nWhat stands, by the tracker's calls:\n"
                                + String.join("\n", stands),
                        failed);
            }
        }
    }

    // ---- every kind at once ----

    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    void everySaveOfManyAtOnceStandsOnceOrIsRefused(final long seed) {
        // Harm: a person's save is told as saved and lost, is written twice, or stands though it
        // was refused, while others save beside it.
        run(seed, rig -> () -> manyAtOnce(rig, new Random(seed)));
    }

    private void manyAtOnce(final ManySavesRig rig, final Random random) throws Exception {
        final List<Save> saves = drawn(rig, random, false);
        final String result = resultOffered(rig);
        final Map<Save, End> ends = new ConcurrentHashMap<>();
        final CountDownLatch sending = new CountDownLatch(CALLERS);
        final AtomicBoolean first = new AtomicBoolean(true);
        // The first write waits until every caller is about to send, so all of them meet.
        rig.tracker.gate(
                request -> {
                    if (request.write() && first.compareAndSet(true, false)) {
                        reached(sending, "every caller sends");
                    }
                });
        final List<Step> callers = new ArrayList<>();
        for (int caller = 0; caller < CALLERS; caller++) {
            final List<Save> own =
                    saves.subList(caller * SAVES_EACH, caller * SAVES_EACH + SAVES_EACH);
            callers.add(
                    () -> {
                        sending.countDown();
                        for (final Save save : own) {
                            ends.put(save, made(rig, save));
                        }
                    });
        }
        callers.addAll(besideTheSaves(rig, result));
        try {
            together(callers);
        } catch (final Throwable failed) {
            // A save written again and again fails some later call first: the repeat is the cause.
            for (final Save save : saves) {
                assertThat(rig.tracker.written().stream().filter(save::wrote).count())
                        .as("times %s stands, before a caller failed: %s", save, failed)
                        .isLessThanOrEqualTo(1);
            }
            throw failed;
        }

        final List<StandInTracker.Written> written = rig.tracker.written();
        // The tracker answered every write, so nobody may be told that nothing is known.
        assertThat(saves.stream().filter(save -> ends.get(save) != End.STANDS))
                .as("the saves not told as saved, though the tracker failed none")
                .isEmpty();
        for (final Save save : saves) {
            assertThat(written.stream().filter(save::wrote).count())
                    .as("times %s stands, told as saved", save)
                    .isEqualTo(1);
            // Each try reads the versions anew, so only a write landing since can refuse it, and
            // each such write refuses it once.
            assertThat(refusals.getOrDefault(save, 0).longValue())
                    .as("times %s was refused, by writes of others on what it rests on", save)
                    .isLessThanOrEqualTo(othersOn(rig, save, written));
            if (save.kind() == Kind.STORY_LIST) {
                assertThat(rig.tracker.childrenOf(save.item()))
                        .as("the list %s went into, which no later list took it from", save)
                        .contains(save.value());
            }
        }
        assertThat(written.stream().filter(each -> each.command() instanceof Command.CreateIssue))
                .as("the issues made, each asked for")
                .allMatch(each -> saves.stream().anyMatch(save -> save.wrote(each)));
        for (final String issue : issuesOf(rig, RESULT_STORY)) {
            assertThat(
                            written.stream()
                                    .filter(each -> each.item().equals(issue))
                                    .filter(
                                            each ->
                                                    each.command() instanceof Command.MoveTo move
                                                            && move.column().equals("Analyzed")))
                    .as("the times the task's result is written on %s", issue)
                    .hasSize(1);
        }
        refusedMovesDropped(rig);
        nothingLeft(rig);
        theBoardIsTheTrackers(rig, written);
    }

    /** What runs beside the callers' saves: a task's result, polls and reads. */
    private static List<Step> besideTheSaves(final ManySavesRig rig, final String result) {
        return List.of(
                () -> {
                    final byte[] handed =
                            WritePaths.resultOf(issuesOf(rig, RESULT_STORY))
                                    .getBytes(StandardCharsets.UTF_8);
                    if (!rig.isLocal()) {
                        rig.takeResult("build", result, handed);
                        return;
                    }
                    // Refused as busy while the other planner writes, and asked for again.
                    awaited(
                            "the task's result taken",
                            () -> {
                                final ResultTaking.Taken taken =
                                        rig.takeResult("build", result, handed);
                                if (taken == ResultTaking.Taken.TAKEN) {
                                    return true;
                                }
                                assertThat(taken)
                                        .as("why the task's result is not taken")
                                        .isEqualTo(ResultTaking.Taken.UNAVAILABLE);
                                // What stands in part is completed by asking again.
                                return false;
                            });
                },
                () -> {
                    for (int at = 0; at < SAVES_EACH; at++) {
                        rig.projects.store(StandInBoard.PROJECT).poll();
                    }
                },
                () -> {
                    for (int at = 0; at < SAVES_EACH; at++) {
                        rig.send("POST", "/refresh", List.of(), "");
                        rig.send("GET", "/stories", List.of(), "");
                    }
                });
    }

    /** The kinds a local directory does not offer: its files hold no comments. */
    private static final Set<Kind> NOT_LOCAL = EnumSet.of(Kind.COMMENT);

    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    void everySaveOfManyAtOnceStandsOnceInALocalDirectoryOrIsRefused(final long seed) {
        // Harm: a person's save to a local project is told as saved and lost, is made twice, or
        // stands though it was refused, while others save beside it.
        run(
                seed,
                ManySavesRig::local,
                rig ->
                        () -> {
                            // One planner's own queue keeps its saves apart, so only a second one
                            // shows that the directory's lock does.
                            try (ManySavesRig other = rig.beside(state.resolve("beside" + seed))) {
                                manyAtOnceLocally(rig, other, new Random(seed));
                            }
                        });
    }

    private void manyAtOnceLocally(
            final ManySavesRig rig, final ManySavesRig other, final Random random)
            throws Exception {
        final List<Save> saves = drawn(rig, random, true);
        final String result = resultOffered(rig);
        final int before = rig.readAnew().issues().size();
        final Map<Save, End> ends = new ConcurrentHashMap<>();
        final CountDownLatch sending = new CountDownLatch(CALLERS);
        final List<Step> callers = new ArrayList<>();
        for (int caller = 0; caller < CALLERS; caller++) {
            final List<Save> own =
                    saves.subList(caller * SAVES_EACH, caller * SAVES_EACH + SAVES_EACH);
            final ManySavesRig planner = caller % 2 == 0 ? rig : other;
            callers.add(
                    () -> {
                        sending.countDown();
                        reached(sending, "every caller sends");
                        for (final Save save : own) {
                            ends.put(save, made(planner, save));
                        }
                    });
        }
        callers.addAll(besideTheSaves(rig, result));
        together(callers);

        assertThat(saves.stream().filter(save -> ends.get(save) != End.STANDS))
                .as("the saves not told as saved, though the directory failed none")
                .isEmpty();
        final Board files = rig.readAnew();
        assertThat(files.faults()).as("the faults of the files").isEmpty();
        for (final Save save : saves) {
            assertThat(timesIn(files, save))
                    .as("times %s stands in the files, told as saved", save)
                    .isEqualTo(1);
        }
        assertThat(files.issues())
                .as("the issues in the files, one more for each asked for")
                .hasSize(
                        before
                                + (int)
                                        saves.stream()
                                                .filter(save -> save.kind() == Kind.NEW_ISSUE)
                                                .count());
        assertThat(issuesOf(rig, RESULT_STORY))
                .as("the issues the task's result is on")
                .allSatisfy(
                        id ->
                                assertThat(files.issue(id).orElseThrow().state())
                                        .as("state of %s", id)
                                        .isEqualTo("Analyzed"));
        assertThat(rig.fileNames())
                .as("the files a save left half done")
                .noneMatch(name -> name.endsWith(".tmp"));
    }

    /**
     * How often a save's value stands in the files; no other save of its kind is on its item, so
     * nothing but a lost write takes it away.
     */
    private static long timesIn(final Board files, final Save save) {
        if (save.kind() == Kind.NEW_ISSUE) {
            final List<String> made =
                    files.issues().stream()
                            .filter(issue -> issue.title().equals(save.value()))
                            .map(Issue::id)
                            .toList();
            assertThat(files.story(save.item()).orElseThrow().issues())
                    .as("the issues of the story %s went into", save)
                    .containsAll(made);
            return made.size();
        }
        if (save.kind() == Kind.STORY_LIST) {
            return files.stories().stream()
                    .filter(story -> story.issues().contains(save.value()))
                    .filter(story -> story.id().equals(save.item()))
                    .count();
        }
        if (save.kind() == Kind.PRIORITY) {
            return files.story(save.item()).orElseThrow().priority().equals(wordOf(save)) ? 1 : 0;
        }
        final Issue issue = files.issue(save.item()).orElseThrow();
        final boolean stands =
                switch (save.kind()) {
                    case TEXT -> issue.title().equals(save.value());
                    case ESTIMATE -> Double.valueOf(save.value()).equals(issue.estimate());
                    case STATE, STAGES -> issue.state().equals(save.value());
                    case WORKER -> issue.worker() == Worker.MANUAL;
                    case BLOCKER -> issue.blockedBy().equals(List.of(save.value()));
                    default -> throw new AssertionError("Not judged: " + save);
                };
        return stands ? 1 : 0;
    }

    /** The planner's word of a priority the tracker names in its own. */
    private static String wordOf(final Save save) {
        return save.value().equals("Urgent") ? "Highest" : save.value();
    }

    @Test
    void theKindsLeftOutOverALocalDirectoryAreRefusedAsNotOffered() {
        // Harm: a kind the local store learns to take is never tried beside others.
        run(
                0,
                ManySavesRig::local,
                rig ->
                        () -> {
                            for (final Kind kind : NOT_LOCAL) {
                                final Save save =
                                        new Save(
                                                0,
                                                kind,
                                                issuesOf(rig, FIRST_STORY).getFirst(),
                                                "Left out.",
                                                Fate.READ);
                                final Sent sent = sent(rig, save, "left-out");
                                assertThat(
                                                rig.answered(
                                                                sent.method(),
                                                                sent.path(),
                                                                sent.ids(),
                                                                sent.body())
                                                        .getContentAsString())
                                        .as("the answer to a save of kind %s", kind)
                                        .contains("urn:porelo-planner:NotOffered");
                            }
                        });
    }

    /** How many writes of others stand on the items a save is judged on. */
    private static long othersOn(
            final ManySavesRig rig, final Save save, final List<StandInTracker.Written> written) {
        final Set<String> restsOn = new HashSet<>(Set.of(save.item()));
        if (save.kind() == Kind.STORY_LIST || save.kind() == Kind.BLOCKER) {
            restsOn.add(save.value());
        }
        restsOn.addAll(rig.tracker.childrenOf(save.item()));
        return written.stream()
                .filter(each -> !save.wrote(each))
                .filter(
                        each ->
                                restsOn.contains(each.item())
                                        || !Collections.disjoint(each.changed(), restsOn))
                .count();
    }

    /**
     * Draws what each caller saves; no two saves of a kind set one value on one item, and over a
     * local directory, whose files keep the last value alone, no two set any value on one item.
     */
    private static List<Save> drawn(
            final ManySavesRig rig, final Random random, final boolean local) {
        final List<Kind> kinds =
                Arrays.stream(Kind.values())
                        .filter(kind -> !local || !NOT_LOCAL.contains(kind))
                        .toList();
        final List<String> stories =
                IntStream.range(0, STORIES)
                        .mapToObj(at -> StandInBoard.story(FIRST_STORY + at))
                        .toList();
        final List<String> issues =
                stories.stream().flatMap(story -> rig.tracker.childrenOf(story).stream()).toList();
        final Set<String> taken = new HashSet<>();
        final List<Save> saves = new ArrayList<>();
        int lists = 0;
        while (saves.size() < CALLERS * SAVES_EACH) {
            final int number = saves.size();
            // Each kind once, then as drawn.
            final Kind kind =
                    number < kinds.size()
                            ? kinds.get(number)
                            : kinds.get(random.nextInt(kinds.size()));
            final String issue = issues.get(random.nextInt(issues.size()));
            final String story = stories.get(random.nextInt(stories.size()));
            final String item =
                    switch (kind) {
                        case NEW_ISSUE, PRIORITY, STORY_LIST -> story;
                        default -> issue;
                    };
            final String value =
                    switch (kind) {
                        case TEXT, COMMENT, NEW_ISSUE -> "Save " + number + " of them.";
                        case ESTIMATE -> String.valueOf(1000 + number);
                        case STATE, STAGES -> "Analyzed";
                        // Never below its issues', which the rules refuse; the tracker's own words.
                        case PRIORITY -> List.of("Urgent", "High").get(random.nextInt(2));
                        case WORKER -> "Manual";
                        // An issue of a story no save is on, five of them in each.
                        case BLOCKER ->
                                rig.tracker
                                        .childrenOf(StandInBoard.story(100 + number / 5))
                                        .get(number % 5);
                        case STORY_LIST -> StandInBoard.free(lists++);
                    };
            final Fate fate = Fate.values()[random.nextInt(Fate.values().length)];
            // Both kinds of moves end in one state, so an issue has one of them.
            final boolean adds = kind == Kind.NEW_ISSUE || kind == Kind.STORY_LIST;
            final String once =
                    (kind == Kind.STAGES ? Kind.STATE : kind)
                            + item
                            + (local && !adds ? "" : value);
            if (taken.add(once)) {
                saves.add(new Save(number, kind, item, value, fate));
            }
        }
        Collections.shuffle(saves, random);
        return saves;
    }

    /** Makes a save until it stands, anew on the versions then seen each time it is refused. */
    private End made(final ManySavesRig rig, final Save save) throws Exception {
        for (int attempt = 1; attempt <= CALLERS * SAVES_EACH; attempt++) {
            final String key = "save-" + save.number() + "-" + attempt;
            final Sent sent = sent(rig, save, key);
            final End end =
                    switch (save.fate()) {
                        case READ -> told(rig, send(rig, sent));
                        case LOST -> {
                            send(rig, sent);
                            looked(rig, key);
                            yield lookedAfter(rig, key, List.of(send(rig, sent)));
                        }
                        case TWICE -> {
                            final List<MockHttpServletResponse> answers =
                                    Collections.synchronizedList(new ArrayList<>());
                            final Step call = () -> answers.add(send(rig, sent));
                            together(List.of(call, call));
                            yield lookedAfter(rig, key, answers);
                        }
                    };
            journal.add(key + " " + save + ": " + end);
            if (end != End.REFUSED) {
                return end;
            }
            if (rig.isLocal()) {
                // Sent again, the same value would be told as saved and hide it.
                assertThat(timesIn(rig.readAnew(), save))
                        .as("times %s stands in the files, told as refused", save)
                        .isZero();
            }
            refusals.merge(save, 1, Integer::sum);
        }
        throw new AssertionError("Refused each time: " + save);
    }

    /**
     * Looks a save up by its key after the last answers its caller got. A local project keeps its
     * keys in memory, so of a refused save, whose key is free again, it cannot tell whether it came
     * before the planner's start; only a save each answer refused may be untold there.
     */
    private End lookedAfter(
            final ManySavesRig rig, final String key, final List<MockHttpServletResponse> answers)
            throws Exception {
        final End end = looked(rig, key);
        if (!rig.isLocal() || end != End.UNTOLD) {
            return end;
        }
        for (final MockHttpServletResponse answer : answers) {
            assertThat(told(rig, answer))
                    .as("the answer to %s, which its lookup tells nothing of", key)
                    .isEqualTo(End.REFUSED);
        }
        return End.REFUSED;
    }

    private static String stateOf(final ManySavesRig rig, final String issue) {
        return rig.projects.store(StandInBoard.PROJECT).board().issue(issue).orElseThrow().state();
    }

    private static Sent sent(final ManySavesRig rig, final Save save, final String key) {
        final ObjectNode body = MeasureRig.JSON.createObjectNode();
        body.put("requestKey", key);
        final String item = save.item();
        final List<String> ids = List.of(item);
        switch (save.kind()) {
            case TEXT -> body.put("title", save.value());
            case ESTIMATE -> body.put("estimateMinutes", Integer.parseInt(save.value()));
            case PRIORITY ->
                    body.put("priority", save.value().equals("Urgent") ? "Highest" : "High");
            case WORKER -> body.put("worker", "MANUAL");
            case BLOCKER -> body.putArray("blockedBy").add(save.value());
            case COMMENT -> {
                body.put("text", save.value());
                return new Sent("POST", "/issues/{id}/comments", ids, body.toString());
            }
            case STATE, STAGES -> {
                final ObjectNode move = body.putArray("moves").addObject();
                move.put("issue", item).put("to", save.value());
                // Made anew after a stage of it stood, it goes on from there.
                if (save.kind() == Kind.STAGES && !stateOf(rig, item).equals("Idea")) {
                    move.putArray("through").add("Idea");
                }
                return new Sent("POST", "/states", List.of(), body.toString());
            }
            case NEW_ISSUE ->
                    body.put("repository", "example-app")
                            .put("title", save.value())
                            .put("mustBeTrue", "It works.")
                            .put("size", "S")
                            .put("story", item);
            case STORY_LIST -> {
                // The list and the versions are of one board, as a window shows them.
                final Board board = rig.projects.store(StandInBoard.PROJECT).board();
                final List<String> list = new ArrayList<>(board.story(item).orElseThrow().issues());
                if (!list.contains(save.value())) {
                    list.add(save.value());
                }
                list.forEach(body.putArray("issues")::add);
                final ObjectNode seen = body.putObject("seen");
                final Basis versions = Basis.of(board);
                Stream.concat(list.stream(), Stream.of(item))
                        .forEach(
                                id ->
                                        seen.put(
                                                id,
                                                Objects.requireNonNull(versions.of(id), id)
                                                        .value()));
                return new Sent("PUT", "/stories/{id}/issues", ids, body.toString());
            }
        }
        body.set("seen", MeasureRig.JSON.readTree(rig.seen(ids)));
        return switch (save.kind()) {
            case TEXT -> new Sent("PUT", "/issues/{id}/text", ids, body.toString());
            case ESTIMATE -> new Sent("PUT", "/issues/{id}/fields", ids, body.toString());
            case PRIORITY -> new Sent("PUT", "/stories/{id}/priority", ids, body.toString());
            case WORKER -> new Sent("PUT", "/issues/{id}/worker", ids, body.toString());
            case BLOCKER -> new Sent("PUT", "/issues/{id}/blockedBy", ids, body.toString());
            default -> new Sent("POST", "/issues", List.of(), body.toString());
        };
    }

    private static MockHttpServletResponse send(final ManySavesRig rig, final Sent sent)
            throws Exception {
        final MockHttpServletResponse answer =
                rig.answered(sent.method(), sent.path(), sent.ids(), sent.body());
        if (answer.getStatus() >= 300) {
            passing(rig, answer.getStatus(), answer.getContentAsString());
        }
        return answer;
    }

    /** What a call's answer tells its caller, a queued save's once it ended. */
    private End told(final ManySavesRig rig, final MockHttpServletResponse answer)
            throws Exception {
        final String body = answer.getContentAsString();
        if (answer.getStatus() >= 300) {
            return End.REFUSED;
        }
        if (answer.getStatus() != 202) {
            return End.STANDS;
        }
        final JsonNode queued = MeasureRig.JSON.readTree(body);
        final String item = queued.at("/items/0/state").asString();
        if (item.equals("REFUSED")) {
            passing(rig, answer.getStatus(), body);
            return End.REFUSED;
        }
        assertThat(item).as("what became of the move in %s", body).isEqualTo("QUEUED");
        return looked(rig, queued.path("save").asString());
    }

    /** Fails for a refusal that another save beside it does not explain. */
    private static void passing(final ManySavesRig rig, final int status, final String body) {
        final List<String> explained =
                new ArrayList<>(
                        List.of(
                                "urn:porelo-planner:ItemChanged",
                                // An issue came into the story the save is on.
                                "urn:porelo-planner:BasisIncomplete"));
        if (rig.isLocal()) {
            // The other planner wrote between each read of the files and the write after it.
            explained.add("urn:porelo-planner:Busy");
            // Between two stages of a move, of which the first stands then.
            explained.add("the next step was refused as ItemChanged");
            explained.add("the next step was refused as Busy");
        }
        assertThat(body)
                .as("why a save is refused beside others, with %s", status)
                .containsAnyOf(explained.toArray(String[]::new));
    }

    /** What the lookup says of a move of which only a stage stands. */
    private static final String PART = "Only part of the save";

    /** Looks a save up by its id or its key until it ended. */
    private End looked(final ManySavesRig rig, final String save) throws Exception {
        final List<End> end = new ArrayList<>();
        awaited(
                "the end of " + save,
                () -> {
                    final MockHttpServletResponse answer =
                            rig.answered("GET", "/saves/{save}", List.of(save), "");
                    final String body = answer.getContentAsString();
                    if (answer.getStatus() != 200) {
                        assertThat(body)
                                .as("what is told of %s", save)
                                .containsAnyOf(
                                        "urn:porelo-planner:NeverTaken",
                                        "urn:porelo-planner:SaveNotTold");
                        end.add(body.contains("NeverTaken") ? End.REFUSED : End.UNTOLD);
                        return true;
                    }
                    final JsonNode state = MeasureRig.JSON.readTree(body);
                    switch (state.path("state").asString()) {
                        case "SAVED" -> end.add(End.STANDS);
                        case "HELD" -> {
                            journal.add(save + " is told as " + body);
                            if (rig.isLocal()) {
                                assertThat(state.path("reason").asString(""))
                                        .as("why %s is refused beside others", save)
                                        .containsAnyOf(
                                                "was changed elsewhere since it was read",
                                                "was busy with another save",
                                                PART);
                            }
                            // A move of which only a stage stands did not reach its last state.
                            end.add(
                                    state.path("ending").asString("").equals("REFUSED")
                                                    || rig.isLocal()
                                                            && state.path("reason")
                                                                    .asString("")
                                                                    .contains(PART)
                                            ? End.REFUSED
                                            : End.UNTOLD);
                        }
                        default -> {
                            return false;
                        }
                    }
                    return true;
                });
        return end.getFirst();
    }

    /**
     * Drops each refused move the planner keeps for the person, as the person does; a save kept for
     * any other reason is none this test explains.
     */
    private static void refusedMovesDropped(final ManySavesRig rig) throws Exception {
        final JsonNode kept =
                MeasureRig.JSON
                        .readTree(rig.send("GET", "/saves", List.of(), "").getContentAsString())
                        .path("saves");
        for (final JsonNode save : kept) {
            assertThat(save.path("ending").asString(""))
                    .as("why %s is kept for the person", save)
                    .isEqualTo("REFUSED");
            rig.send("DELETE", "/saves/{save}", List.of(save.path("id").asString()), "");
        }
    }

    private static void nothingLeft(final ManySavesRig rig) throws Exception {
        assertThat(rig.send("GET", "/saves", List.of(), "").getContentAsString())
                .as("the saves held for a person")
                .isEqualTo("{\"saves\":[]}");
        assertThat(rig.projects.tracker().held(StandInBoard.PROJECT).groups())
                .as("the saves left in the outbox")
                .isEmpty();
    }

    /** Compares each issue written with what the planner answers once its board is read anew. */
    private static void theBoardIsTheTrackers(
            final ManySavesRig rig, final List<StandInTracker.Written> written) throws Exception {
        rig.projects.store(StandInBoard.PROJECT).refresh();
        final List<String> issues =
                written.stream()
                        .map(StandInTracker.Written::item)
                        .filter(id -> !id.isEmpty() && rig.tracker.childrenOf(id).isEmpty())
                        .distinct()
                        .toList();
        for (final String id : issues) {
            final JsonNode issue =
                    MeasureRig.JSON
                            .readTree(
                                    rig.send("GET", "/issues/{id}", List.of(id), "")
                                            .getContentAsString())
                            .path("issue");
            final StandInTracker.Held held = rig.tracker.held(id);
            assertThat(issue.path("title").asString())
                    .as("title of %s", id)
                    .isEqualTo(held.title());
            assertThat(held.at(issue.path("state").asString()))
                    .as("whether %s stands in %s at the tracker", id, issue.path("state"))
                    .isTrue();
            assertThat(issue.path("worker").asString())
                    .as("worker of %s", id)
                    .isEqualToIgnoringCase(String.valueOf(held.field(FieldNames.WORKER)));
            final List<String> blockers = new ArrayList<>();
            issue.path("blockedBy").forEach(each -> blockers.add(each.asString()));
            assertThat(blockers)
                    .as("blockers of %s", id)
                    .containsExactlyInAnyOrderElementsOf(held.blockers());
        }
    }

    // ---- one issue ----

    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    void theSavesOfOneIssueStandInTheOrderThePlannerTookThem(final long seed) {
        // Harm: a later save of an issue stands before an earlier one, so what a person set last
        // is written over by what was set before it.
        run(seed, rig -> () -> inOrder(rig, new Random(seed)));
    }

    private void inOrder(final ManySavesRig rig, final Random random) throws Exception {
        final String issue = issuesOf(rig, FIRST_STORY).getFirst();
        final List<Boolean> comments = new ArrayList<>(Collections.nCopies(20, true));
        comments.addAll(Collections.nCopies(10, false));
        Collections.shuffle(comments, random);
        final List<String> taken = new ArrayList<>(List.of("The first."));
        final List<String> queued = new ArrayList<>();
        final List<Caller> callers = new ArrayList<>();
        try (Held first = new Held(rig, comment(rig, issue, "The first."))) {
            String to = "Analyzed";
            for (int at = 0; at < comments.size(); at++) {
                if (comments.get(at)) {
                    final String text = "Comment " + at + ".";
                    final Caller caller = new Caller(comment(rig, issue, text));
                    callers.add(caller);
                    awaited(
                            "the planner takes " + text,
                            () -> caller.ended() || StandingSave.waitsForItsTurn(caller.thread));
                    taken.add(text);
                } else {
                    final String answer =
                            rig.send(
                                            "POST",
                                            "/states",
                                            List.of(),
                                            "{\"moves\":[{\"issue\":\""
                                                    + issue
                                                    + "\",\"to\":\""
                                                    + to
                                                    + "\"}]}")
                                    .getContentAsString();
                    assertThat(answer).as("the move to %s as it is taken", to).contains("QUEUED");
                    queued.add(MeasureRig.JSON.readTree(answer).path("save").asString());
                    taken.add(to);
                    to = to.equals("Analyzed") ? "Backlog" : "Analyzed";
                }
                journal.add("taken: " + taken.getLast());
            }
            assertThat(first.ended()).as("whether the save all others wait for ended").isFalse();
        }
        for (final Caller caller : callers) {
            caller.end();
        }
        for (final String save : queued) {
            looked(rig, save);
        }
        for (final String save : queued) {
            assertThat(looked(rig, save))
                    .as("how the queued move %s ended", save)
                    .isEqualTo(End.STANDS);
        }

        assertThat(
                        rig.tracker.written().stream()
                                .filter(each -> each.item().equals(issue))
                                .map(
                                        each ->
                                                switch (each.command()) {
                                                    case Command.AddComment add -> add.text();
                                                    case Command.MoveTo move -> move.column();
                                                    default -> each.command().toString();
                                                }))
                .as("what stands on the issue, in the order written")
                .containsExactlyElementsOf(taken);
        nothingLeft(rig);
    }

    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    void ofTenEditsOfOneTextSentWithOneVersionOneStands(final long seed) {
        // Harm: a person's text is written over by another who never saw it.
        run(
                seed,
                rig ->
                        () -> {
                            final String issue =
                                    issuesOf(
                                                    rig,
                                                    FIRST_STORY
                                                            + (int) (Math.floorMod(seed, STORIES)))
                                            .getFirst();
                            final String seen = rig.seen(List.of(issue));
                            final Map<String, MockHttpServletResponse> answers =
                                    new ConcurrentHashMap<>();
                            together(
                                    IntStream.range(0, 10)
                                            .mapToObj(at -> "Title " + at)
                                            .map(
                                                    title ->
                                                            (Step)
                                                                    () ->
                                                                            answers.put(
                                                                                    title,
                                                                                    titled(
                                                                                            rig,
                                                                                            issue,
                                                                                            title,
                                                                                            seen)))
                                            .toList());

                            final Map<String, MockHttpServletResponse> refused =
                                    new LinkedHashMap<>(answers);
                            refused.values().removeIf(each -> each.getStatus() == 200);
                            assertThat(refused).as("the edits refused").hasSize(9);
                            for (final MockHttpServletResponse each : refused.values()) {
                                assertThat(each.getContentAsString())
                                        .as("why an edit is refused")
                                        .contains("urn:porelo-planner:ItemChanged");
                            }
                            assertThat(
                                            rig.tracker.written().stream()
                                                    .filter(each -> each.item().equals(issue))
                                                    .map(StandInTracker.Written::command)
                                                    .map(each -> ((Command.SetTitle) each).title()))
                                    .as("the titles written")
                                    .hasSize(1)
                                    .doesNotContainAnyElementsOf(refused.keySet());
                        });
    }

    private static MockHttpServletResponse titled(
            final ManySavesRig rig, final String issue, final String title, final String seen)
            throws Exception {
        return rig.answered(
                "PUT",
                "/issues/{id}/text",
                List.of(issue),
                "{\"title\":\"" + title + "\",\"seen\":" + seen + "}");
    }

    private static Step comment(final ManySavesRig rig, final String issue, final String text) {
        return () ->
                rig.send(
                        "POST",
                        "/issues/{id}/comments",
                        List.of(issue),
                        "{\"text\":\"" + text + "\"}");
    }

    // ---- beside a save of another issue ----

    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    void besideASaveOfOtherIssuesASaveWaitsForOneTurnOfTheBoardAlone(final long seed) {
        // Harm: a person's save hangs for as long as somebody else's large change of other issues
        // is written.
        run(seed, rig -> () -> besideOthers(rig, new Random(seed)));
    }

    private void besideOthers(final ManySavesRig rig, final Random random) throws Exception {
        final List<String> changed = issuesOf(rig, 60).subList(0, 4);
        final String large = sizes(changed);
        // One of each kind, each on an issue or a story of its own, and two more moves, since moves
        // are queued and have to go on beside each other too.
        final List<Save> saves = new ArrayList<>();
        for (final Kind kind : Kind.values()) {
            if (kind != Kind.STAGES) {
                final String story = StandInBoard.story(FIRST_STORY + kind.ordinal());
                final String item =
                        switch (kind) {
                            case NEW_ISSUE, PRIORITY, STORY_LIST -> story;
                            default -> rig.tracker.childrenOf(story).getFirst();
                        };
                final String value =
                        switch (kind) {
                            case ESTIMATE -> "77";
                            case STATE -> "Analyzed";
                            case PRIORITY -> "High";
                            case WORKER -> "Manual";
                            case BLOCKER, STORY_LIST -> StandInBoard.free(kind.ordinal());
                            default -> "Beside.";
                        };
                saves.add(new Save(kind.ordinal(), kind, item, value, Fate.READ));
            }
        }
        for (int more = 0; more < 2; more++) {
            final int number = Kind.values().length + more;
            final String story = StandInBoard.story(FIRST_STORY + number);
            final String item = rig.tracker.childrenOf(story).getFirst();
            saves.add(new Save(number, Kind.STATE, item, "Analyzed", Fate.READ));
        }
        Collections.shuffle(saves, random);
        int moves = 0;
        final String result = resultOffered(rig);
        final List<String> resultIssues = issuesOf(rig, RESULT_STORY);
        final List<Caller> callers = new ArrayList<>();
        final int before;
        try (Held held = new Held(rig, () -> rig.send("POST", "/changes", List.of(), large))) {
            before = rig.tracker.written().size();
            for (final Save save : saves) {
                final Sent sent = sent(rig, save, "beside-" + save.number());
                final Caller caller =
                        new Caller(
                                () ->
                                        assertThat(told(rig, send(rig, sent)))
                                                .as("how %s ended", save)
                                                .isEqualTo(End.STANDS));
                callers.add(caller);
                if (save.kind() == Kind.STATE) {
                    moves++;
                }
                final int queued = moves;
                // A queued move waits on a thread of its own, after its call was answered.
                awaited(
                        save + " waits for the turn under way and for nothing else",
                        () ->
                                caller.ended()
                                        || (save.kind() == Kind.STATE
                                                ? queuedSaves()
                                                                .filter(
                                                                        StandingSave
                                                                                ::waitsForTheBoard)
                                                                .count()
                                                        == queued
                                                : StandingSave.waitsForTheBoard(caller.thread)));
                assertThat(caller.ended()).as("whether %s ended beside a turn", save).isFalse();
            }
            final Caller task =
                    new Caller(
                            () ->
                                    rig.takeResult(
                                            "build",
                                            result,
                                            WritePaths.resultOf(resultIssues)
                                                    .getBytes(StandardCharsets.UTF_8)));
            callers.add(task);
            awaited(
                    "a task's result waits for the turn under way and for nothing else",
                    () -> task.ended() || StandingSave.waitsForTheBoard(task.thread));
            assertThat(held.ended()).as("whether the large change ended while held").isFalse();
        }
        for (final Caller caller : callers) {
            caller.end();
        }

        final List<StandInTracker.Written> written =
                rig.tracker.written().subList(before, rig.tracker.written().size());
        for (final Save save : saves) {
            final int own =
                    written.stream()
                            .filter(save::wrote)
                            .mapToInt(StandInTracker.Written::call)
                            .min()
                            .orElseThrow(() -> new AssertionError("Not written: " + save));
            oneTurnAtMost(written, own, changed, String.valueOf(save));
        }
        final int own =
                written.stream()
                        .filter(each -> resultIssues.contains(each.item()))
                        .mapToInt(StandInTracker.Written::call)
                        .min()
                        .orElseThrow();
        oneTurnAtMost(written, own, changed, "the task's result");
        assertThat(
                        written.stream()
                                .filter(each -> changed.contains(each.item()))
                                .map(StandInTracker.Written::call)
                                .distinct())
                .as("the turns of the large change, more than one or nothing is shown")
                .hasSizeGreaterThan(1);
        nothingLeft(rig);
    }

    /**
     * The turns of the large change before the call that wrote a save beside it. One it shares with
     * another save is none: that call goes out before this save with the large change or without.
     */
    private static void oneTurnAtMost(
            final List<StandInTracker.Written> written,
            final int own,
            final List<String> changed,
            final String save) {
        final Set<Integer> shared =
                written.stream()
                        .filter(each -> !changed.contains(each.item()))
                        .map(StandInTracker.Written::call)
                        .collect(java.util.stream.Collectors.toSet());
        assertThat(
                        written.stream()
                                .filter(each -> each.call() < own && changed.contains(each.item()))
                                .map(StandInTracker.Written::call)
                                .filter(call -> !shared.contains(call))
                                .distinct())
                .as("the turns of the large change %s waited for", save)
                .hasSizeLessThanOrEqualTo(1);
    }

    private static String sizes(final List<String> issues) {
        final ObjectNode body = MeasureRig.JSON.createObjectNode();
        for (final String id : issues) {
            final ObjectNode edit = body.withArray("updates").addObject();
            edit.put("issue", id).put("size", "L");
        }
        return body.toString();
    }

    /** The threads that write the queued saves. */
    private static Stream<Thread> queuedSaves() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith(CommandRunner.SAVE_THREAD));
    }

    // ---- callers and waits ----

    /** A caller on a thread of its own. */
    private static final class Caller {

        final Thread thread;

        private final CompletableFuture<Void> end = new CompletableFuture<>();

        Caller(final Step call) {
            thread = StandingSave.started(call::run, end);
            thread.start();
        }

        boolean ended() {
            return end.isDone();
        }

        /** Waits for its call's end and fails as it failed. */
        void end() throws Exception {
            end.get(LONGEST_SECONDS, TimeUnit.SECONDS);
        }
    }

    /** A save whose first write stands at the tracker unanswered, until it is closed. */
    private static final class Held implements AutoCloseable {

        private final CountDownLatch released = new CountDownLatch(1);

        private final Caller caller;

        Held(final ManySavesRig rig, final Step save) throws Exception {
            final CountDownLatch standing = new CountDownLatch(1);
            final AtomicBoolean first = new AtomicBoolean(true);
            rig.tracker.gate(
                    request -> {
                        if (request.write() && first.compareAndSet(true, false)) {
                            standing.countDown();
                            reached(released, "the held save is let go");
                        }
                    });
            caller = new Caller(save);
            awaited(
                    "the save to hold is at the tracker",
                    () -> caller.ended() || standing.getCount() == 0);
            if (caller.ended()) {
                caller.end();
                throw new AssertionError("The save to hold ended without a write");
            }
        }

        boolean ended() {
            return caller.ended();
        }

        @Override
        public void close() throws Exception {
            released.countDown();
            caller.end();
        }
    }

    /** Runs the steps at once, each on a thread of its own, and fails as the first that failed. */
    private static void together(final List<Step> steps) throws Exception {
        final List<Caller> callers = steps.stream().map(Caller::new).toList();
        for (final Caller caller : callers) {
            caller.end();
        }
    }

    private static void reached(final CountDownLatch latch, final String what) {
        try {
            if (!latch.await(LONGEST_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("Never seen: " + what);
            }
        } catch (final InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new AssertionError(what, stopped);
        }
    }

    @FunctionalInterface
    private interface Seen {
        boolean now() throws Exception;
    }

    /** Waits until something is seen; the pause between two looks decides nothing. */
    private static void awaited(final String what, final Seen seen) throws Exception {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(LONGEST_SECONDS);
        while (!seen.now()) {
            if (System.nanoTime() - until > 0) {
                throw new AssertionError("Never seen: " + what);
            }
            Thread.sleep(2);
        }
    }

    // ---- the task's result ----

    private static List<String> issuesOf(final ManySavesRig rig, final int story) {
        return rig.tracker.childrenOf(StandInBoard.story(story));
    }

    /** Starts a task's analysis of a story and answers its offer, whose result is then taken. */
    private static String resultOffered(final ManySavesRig rig) throws Exception {
        final String story = StandInBoard.story(RESULT_STORY);
        final List<String> seen = new ArrayList<>(issuesOf(rig, RESULT_STORY));
        seen.add(story);
        final String offer =
                MeasureRig.JSON
                        .readTree(
                                rig.send(
                                                "POST",
                                                "/stories/{id}/work",
                                                List.of(story),
                                                WritePaths.order(
                                                        story, "In analysis", rig.seen(seen)))
                                        .getContentAsString())
                        .at("/tasks/0/offer")
                        .asString();
        rig.send("POST", "/tasks/build/events", List.of(), WritePaths.event(offer, "STARTED", ""));
        return offer;
    }
}
