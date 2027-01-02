package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.fuin.porelo.planner.app.RequestBodiesCorpus.Form;
import org.fuin.porelo.planner.app.RequestBodiesCorpus.Prepared;
import org.fuin.porelo.planner.app.RequestBodiesCorpus.Variant;
import org.fuin.porelo.planner.store.local.ItemsDirectories;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the running planner answers to every request body of its interface, good and faulty, held
 * against recorded files. Each body is sent over the person's socket through the planner's own
 * filters, message conversion, controllers and error handling; only porelod, Git and the tracker
 * are stood in for. The faults are made from the good body: every member at every depth left out,
 * null, doubled and of a wrong type, every whole number with a fractional part or too large, and
 * the body as bytes JSON does not take and as large as each reader takes.
 *
 * <p>A refusal is recorded with its status, content type, name, words and parameters, a success
 * with its status and content type and, where the call writes an item, with the item read after it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RequestBodiesCorpusTest {

    /** Set to write the files from the running planner instead of comparing with them. */
    static final String RECORD = "planner.bodies.record";

    private static final Path FILES = Path.of("src/test/resources/corpus/bodies");

    /** What is sent as a value, and as the name of an unknown or a doubled member. */
    static final String MARKER = "MARKER-SENT-TEXT";

    /**
     * The refusals that repeat {@link #MARKER}, each as {@code <form> <case>: <where>}; as an id it
     * is well formed, so it is named as the item the board does not hold.
     */
    private static final Set<String> REPEATED =
            Set.of(
                    "setStoryText labels/0: another text: the answer",
                    "setStoryText sections/0/heading: another text: the answer",
                    "setStoryText sections/0/heading: another text: the log",
                    "setIssueText labels/0: another text: the answer",
                    "setIssueText sections/0/heading: another text: the answer",
                    "setIssueText sections/0/heading: another text: the log",
                    "createIssue story: another text: the answer",
                    "previewMoves moves/0/to: another text: the answer",
                    "movesOverWork moves/0/to: another text: the answer",
                    "saveMoves moves/0/to: another text: the answer",
                    "stopStoryWork move/moves/0/to: another text: the answer",
                    "setPlanInputs issueOrder/0: another text: the answer",
                    "previewPlan inputs/issueOrder/0: another text: the answer",
                    "putVariant inputs/issueOrder/0: another text: the answer",
                    "makeAnalysis seen: an unknown member: the answer",
                    "answerAnalysisPoint point: another text: the answer",
                    "orderStoryWork-analysis analysis/agents/0/agent: another text: the"
                            + " answer",
                    "answerAnalysisQuestions answers/0/choice: another text: the answer",
                    "answerAnalysisQuestions answers/0/question: another text: the answer",
                    "moveIssues moves/0/to: another text: an item's refusal",
                    "moveIssues moves/0/through/0: another text: an item's refusal",
                    "applyBoardChange creates/0/blockedBy/0: another text: an item's refusal",
                    "applyBoardChange creates/0/story: another text: an item's refusal",
                    "applyBoardChange updates/0/blockedBy/0: another text: an item's refusal",
                    "applyBoardChange updates/0/state: another text: an item's refusal",
                    "applyBoardChange updates/0/story: another text: an item's refusal",
                    "addUnlistedIssue issue: another text: the answer",
                    "applyBoardChange updates/0/issue: another text: an item's refusal",
                    "chooseReading story: another text: the answer",
                    "createStory-existing existing/0: another text: the answer",
                    "makeAnalysis stories/0: another text: the answer",
                    "moveIssues moves/0/issue: another text: an item's refusal",
                    "movesOverWork moves/0/issue: another text: the answer",
                    "movesOverWork moves/1/story: another text: the answer",
                    "previewCorrection story: another text: the answer",
                    "previewMoves moves/0/issue: another text: the answer",
                    "previewMoves moves/1/story: another text: the answer",
                    "previewPlan story: another text: the answer",
                    "saveCorrection story: another text: the answer",
                    "saveMoves moves/0/issue: another text: the answer",
                    "saveMoves moves/1/story: another text: the answer",
                    "setBlockedBy blockedBy/0: another text: the answer",
                    "setFieldsOfMany issues/0/issue: another text: an item's refusal",
                    "setFieldsOfMany issues/0/story: another text: an item's refusal",
                    "setFieldsOfMany stories/0/story: another text: an item's refusal",
                    "setStoryIssues issues/0: another text: the answer",
                    "stopStoryWork move/moves/0/issue: another text: the answer");

    /** What differs from run to run in any text of an answer, and what stands for it. */
    private static final Map<Pattern, String> MASKED = masked();

    private static Map<Pattern, String> masked() {
        final Map<Pattern, String> masked = new LinkedHashMap<>();
        masked.put(Pattern.compile("/[^\"]*porelo-planner-runtime[^/\"]*"), "<directory>");
        masked.put(Pattern.compile("corpus-[0-9]+"), "<project>");
        masked.put(
                Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"),
                "<id>");
        masked.put(Pattern.compile("\\b([0-9a-f]{64}|[0-9a-f]{40})\\b"), "<version>");
        masked.put(
                Pattern.compile("20[0-9]{2}-[0-9]{2}-[0-9]{2}T[0-9:.]+(Z|[+-][0-9]{2}:?[0-9]{2})"),
                "<time>");
        masked.put(Pattern.compile("\\ba[0-9a-f]{20}\\b"), "<analysis>");
        return masked;
    }

    /** Answered over the tasks' socket alone, so no body of the person's reaches them. */
    private static final Set<String> TASKS_ALONE =
            Set.of(
                    "POST /projects/{project}/plans/{plan}/inputs",
                    "POST /projects/{project}/plans/{plan}/stories/{story}/split",
                    "POST /projects/{project}/plans/{plan}/tasks/{task}/report");

    /** The largest bodies the readers and the planner's filter take, each beside its excess. */
    private static final List<Integer> SIZES = List.of(8192, 65536, 131072, 1056672);

    private static final int TOO_DEEP = 1500;

    private static final JsonMapper JSON = BodiesRig.JSON;

    private static final Path RUNTIME = create();

    private static final BodiesRig RIG = rig();

    @TestBean PoreloCalls poreloCalls;
    @TestBean WorkRecord workRecord;
    @TestBean TrackerProjects trackerProjects;
    @TestBean Projects projects;
    @TestBean ItemsDirectories itemsDirectories;
    @TestBean PlanListService.Records planListRecords;

    static PoreloCalls poreloCalls() {
        return RIG.porelo();
    }

    static WorkRecord workRecord() {
        return RIG.records;
    }

    static TrackerProjects trackerProjects() {
        return RIG.tracker;
    }

    static Projects projects() {
        return RIG.projects;
    }

    static ItemsDirectories itemsDirectories() {
        return RIG.directories;
    }

    static PlanListService.Records planListRecords() {
        return (project, since) -> RIG.spent(project);
    }

    private static Path create() {
        try {
            return RuntimeDirectories.create();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A directory a project may keep its items in. */
    static String items() {
        return RIG.folder.resolve("items").toString();
    }

    private static BodiesRig rig() {
        try {
            return new BodiesRig(BodiesRig.folder(RUNTIME.resolve("home")));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void directories(final DynamicPropertyRegistry registry) {
        registry.add("planner.runtime-directory", RUNTIME::toString);
        registry.add("planner.log.base", RUNTIME::toString);
        registry.add("planner.state.base", RUNTIME::toString);
    }

    @AfterAll
    static void deleteRuntimeDirectory() throws IOException {
        RIG.end();
        RuntimeDirectories.delete(RUNTIME);
    }

    /** Every line logged, at the most a person can have the planner log. */
    private static final class Lines extends AppenderBase<ILoggingEvent> {

        private final Queue<String> lines = new ConcurrentLinkedQueue<>();

        @Override
        protected void append(final ILoggingEvent event) {
            final StringBuilder line = new StringBuilder(event.getFormattedMessage());
            for (IThrowableProxy cause = event.getThrowableProxy();
                    cause != null;
                    cause = cause.getCause()) {
                line.append(' ').append(cause.getMessage());
            }
            lines.add(line.toString());
        }
    }

    private final Lines log = new Lines();

    private @Nullable Level level;

    private static Logger root() {
        return (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    }

    private static Logger planner() {
        return (Logger) LoggerFactory.getLogger("org.fuin.porelo.planner");
    }

    @BeforeEach
    void listen(@Autowired final AnalysisService analyses) {
        RIG.analyses = analyses;
        level = planner().getLevel();
        planner().setLevel(Level.DEBUG);
        log.start();
        root().addAppender(log);
    }

    @AfterEach
    void listenNoMore() {
        root().detachAppender(log);
        planner().setLevel(level);
    }

    static Stream<Form> forms() {
        return RequestBodiesCorpus.FORMS.stream();
    }

    // Harm: a body the planner refused is taken, one it took is refused, or a refusal loses the
    // words the window shows the person, because a body is read in another way than before.
    @ParameterizedTest(name = "{0}")
    @MethodSource("forms")
    void everyBodyIsAnsweredAsRecorded(final Form form) throws Exception {
        final Map<String, String> answers = new LinkedHashMap<>();
        final Set<String> repeated = new TreeSet<>();
        BodiesRig.@Nullable World world = null;
        Prepared prepared = null;
        String body = "";
        for (final Variant each : variants(form)) {
            if (world == null) {
                world = form.local() ? RIG.local() : RIG.world();
                prepared = form.prepare().of(new Calls(world));
                if (body.isEmpty()) {
                    body = masked(JSON.writeValueAsString(prepared.body()));
                }
            }
            final byte[] sent = each.sent().apply(prepared.body().deepCopy());
            log.lines.clear();
            final Received answer =
                    new Calls(world)
                            .send(
                                    form.method(),
                                    each.project() == null
                                            ? prepared.path()
                                            : prepared.path()
                                                    .replace(world.project, each.project()),
                                    each.type(),
                                    sent);
            final int status = answer.status();
            final List<String> logged = List.copyOf(log.lines);
            if (status >= 400) {
                if (answer.body().contains(MARKER)) {
                    repeated.add(form.name() + " " + each.name() + ": the answer");
                }
                if (logged.stream().anyMatch(line -> line.contains(MARKER))) {
                    repeated.add(form.name() + " " + each.name() + ": the log");
                }
            }
            if (refusalsWithin(answer).contains(MARKER)) {
                repeated.add(form.name() + " " + each.name() + ": an item's refusal");
            }
            if (each.name().equals(RequestBodiesCorpus.GOOD)) {
                heard("Call " + form.method());
                assertThat(status)
                        .as("the good body of %s: %s", form.name(), answer.body())
                        .isBetween(200, 299);
                assertThat(refusalsWithin(answer))
                        .as("the items of the good body of %s refused", form.name())
                        .isEmpty();
            }
            answers.put(each.name(), recorded(answer, status < 300 ? prepared.after() : null));
            if (status < 400 || status >= 500) {
                // What it wrote would be another start for the next body.
                world.leave();
                world = null;
            }
        }
        if (world != null) {
            world.leave();
        }

        final Path file = FILES.resolve(form.name() + ".json");
        final String text = text(form, body, answers);
        if (Boolean.getBoolean(RECORD)) {
            record(System.getenv(), file, text);
        }
        assertThat(repeated)
                .as("the refusals that repeat what was sent")
                .isEqualTo(
                        new TreeSet<>(
                                REPEATED.stream()
                                        .filter(line -> line.startsWith(form.name() + " "))
                                        .toList()));
        assertThat(file)
                .as("the record of %s; write it with -D%s=true", form.name(), RECORD)
                .exists();
        final JsonNode kept = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
        assertThat(differences(kept.path("answers"), answers))
                .as("the answers that differ from %s", file)
                .isEmpty();
        assertThat(text)
                .as("the call and the good body of %s", file)
                .isEqualTo(Files.readString(file, StandardCharsets.UTF_8));
    }

    static Stream<Form> formsOnATracker() {
        return forms().filter(form -> !form.local());
    }

    // Harm: a project whose tracker names its issues in a form of its own, with no repository and
    // no number sign in it, cannot be read, planned, changed or worked.
    @ParameterizedTest(name = "{0}")
    @MethodSource("formsOnATracker")
    void everyGoodBodyIsTakenAlikeWithTheIdsOfATrackerWithKeys(final Form form) throws Exception {
        final BodiesRig.World world = RIG.keyed();
        final Calls calls = new Calls(world);
        final Prepared prepared = form.prepare().of(calls);

        final Received answer =
                calls.send(
                        form.method(), prepared.path(), JSON.writeValueAsString(prepared.body()));

        assertThat(answer.status()).as("%s: %s", form.name(), answer.body()).isBetween(200, 299);
        assertThat(refusalsWithin(answer)).as("the items of %s refused", form.name()).isEmpty();
        final JsonNode kept =
                JSON.readTree(
                                Files.readString(
                                        FILES.resolve(form.name() + ".json"),
                                        StandardCharsets.UTF_8))
                        .path("answers")
                        .path(RequestBodiesCorpus.GOOD);
        assertThat(unnamed(JSON.readTree(recorded(answer, prepared.after()))))
                .as("what %s wrote, but for how the tracker names it", form.name())
                .isEqualTo(unnamed(kept));
        world.leave();
    }

    /** The node without what a tracker says of an id: its address, its order and its short name. */
    private static JsonNode unnamed(final JsonNode node) {
        if (node instanceof final ObjectNode object) {
            object.remove(List.of("link", "sortKey", "shortName"));
        }
        node.forEach(RequestBodiesCorpusTest::unnamed);
        return node;
    }

    /** Waits for the call's own line, which may follow its answer, so what is logged is heard. */
    private void heard(final String start) throws InterruptedException {
        for (int tries = 0; tries < 500; tries++) {
            if (log.lines.stream().anyMatch(line -> line.startsWith(start))) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("no line of the call was logged: " + log.lines);
    }

    // Harm: a body dropped from the corpus keeps its file, which then looks checked.
    @Test
    void everyFileIsOneFormsRecord() throws IOException {
        assertThat(RequestBodiesCorpus.FORMS.stream().map(Form::operation).distinct())
                .as("the operations that take a body")
                .hasSize(47);
        if (Boolean.getBoolean(RECORD)) {
            return;
        }
        try (Stream<Path> files = Files.list(FILES)) {
            assertThat(files.map(file -> file.getFileName().toString()))
                    .as("the recorded files")
                    .containsExactlyInAnyOrderElementsOf(
                            RequestBodiesCorpus.FORMS.stream()
                                    .map(form -> form.name() + ".json")
                                    .toList());
        }
    }

    // Harm: a member the description takes has no null in the corpus, so a reading that now passes
    // over it, or no longer does, is not seen.
    @Test
    void everyMemberTheDescriptionNamesIsSentAsNull() throws Exception {
        final Map<String, Set<String>> missing = new LinkedHashMap<>();
        for (final Form form : RequestBodiesCorpus.FORMS) {
            final Set<String> sent = new java.util.HashSet<>();
            variants(form).forEach(each -> sent.add(each.name()));
            final Set<String> left =
                    missing.computeIfAbsent(
                            form.method() + " " + form.operation(), any -> all(form));
            final BodiesRig.World world = form.local() ? RIG.local() : RIG.world();
            final ObjectNode good = form.prepare().of(new Calls(world)).body();
            world.leave();
            left.removeIf(
                    member ->
                            sent.contains(member + ": null")
                                    || sent.contains(
                                            where(
                                                            RequestMembers.filled(
                                                                    good,
                                                                    List.of(member.split("/"))))
                                                    + ": null"));
        }
        missing.values().removeIf(Set::isEmpty);

        assertThat(missing).as("the members never sent as null").isEmpty();
        assertThat(missing(RequestBodiesCorpus.FORMS))
                .as("the operations with a body the corpus does not send")
                .isEmpty();
    }

    private static Set<String> all(final Form form) {
        final Set<String> all = new TreeSet<>();
        RequestMembers.of(form).forEach(member -> all.add(String.join("/", member)));
        assertThat(all).as("the described members of %s", form.name()).isNotEmpty();
        return all;
    }

    private static Set<String> missing(final List<Form> forms) {
        final Set<String> described = new TreeSet<>(RequestMembers.operations());
        described.removeAll(TASKS_ALONE);
        forms.forEach(form -> described.remove(form.method() + " " + form.operation()));
        return described;
    }

    // Harm: a build that writes the files it checks passes whatever the planner answers.
    @Test
    void recordingIsRefusedWhereTheEnvironmentNamesCi() {
        final Path file = RUNTIME.resolve("refused.json");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> record(Map.of("CI", "true"), file, "{}"))
                .as("the refusal")
                .hasMessageContaining("CI");

        assertThat(file).as("nothing written").doesNotExist();
    }

    private static void record(
            final Map<String, String> environment, final Path file, final String text)
            throws IOException {
        if (environment.containsKey("CI")) {
            throw new IllegalStateException(
                    "the answers are recorded only by hand, never where CI is set");
        }
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static List<String> differences(
            final JsonNode kept, final Map<String, String> answers) {
        final List<String> differences = new ArrayList<>();
        final Set<String> names = new java.util.LinkedHashSet<>(kept.propertyNames());
        names.addAll(answers.keySet());
        for (final String name : names) {
            final String before = kept.has(name) ? kept.get(name).toString() : "nothing";
            final String now = answers.getOrDefault(name, "nothing");
            if (!kept.has(name)
                    || !answers.containsKey(name)
                    || !kept.get(name).equals(JSON.readTree(now))) {
                differences.add(name + "\n    recorded " + before + "\n    answered " + now);
            }
        }
        return differences;
    }

    // ---- what is recorded ----

    /** One answer a line, so a change reads as the lines it touched. */
    private static String text(
            final Form form, final String body, final Map<String, String> answers) {
        final StringBuilder text = new StringBuilder("{\n");
        text.append("  \"call\": ")
                .append(JSON.writeValueAsString(form.method() + " " + form.operation()))
                .append(",\n  \"body\": ")
                .append(body)
                .append(",\n  \"answers\": {\n");
        final List<String> lines = new ArrayList<>();
        answers.forEach(
                (name, answer) ->
                        lines.add("    " + JSON.writeValueAsString(name) + ": " + answer));
        return text.append(String.join(",\n", lines)).append("\n  }\n}\n").toString();
    }

    /** The refusals of single items in an answer of a success. */
    private static String refusalsWithin(final Received answer) {
        final StringBuilder refusals = new StringBuilder();
        if (answer.status() < 300) {
            for (final String each : ITEMS) {
                for (final JsonNode item : items(answer, each)) {
                    if (item.has("refusal")) {
                        refusals.append(item.get("refusal"));
                    }
                }
            }
        }
        return refusals.toString();
    }

    /** The members a call that writes many items answers what became of each in. */
    private static final List<String> ITEMS = List.of("results", "items");

    private static JsonNode items(final Received answer, final String member) {
        return answer.body().startsWith("{")
                ? JSON.readTree(answer.body()).path(member)
                : JSON.missingNode();
    }

    private static String recorded(
            final Received answer, final java.util.concurrent.@Nullable Callable<JsonNode> after)
            throws Exception {
        final ObjectNode record = JSON.createObjectNode();
        record.put("status", answer.status());
        answer.headers().firstValue("Content-Type").ifPresent(type -> record.put("type", type));
        if (answer.status() < 300) {
            // A call that writes many items refuses each on its own, in an answer of a success.
            for (final String each : ITEMS) {
                final JsonNode items = items(answer, each);
                if (items.valueStream()
                        .anyMatch(item -> item.has("outcome") || item.has("refusal"))) {
                    record.set(each, items);
                }
            }
            if (after != null) {
                record.set("after", after.call());
            }
        } else if (answer.body().startsWith("{")) {
            final ObjectNode problem = (ObjectNode) JSON.readTree(answer.body());
            if (problem.has("title")) {
                record.set("name", problem.get("title"));
                record.set("words", problem.path("detail"));
                if (problem.has("parameters")) {
                    record.set("parameters", problem.get("parameters"));
                }
            } else {
                record.set("answer", problem);
            }
        } else if (!answer.body().isEmpty()) {
            record.put("text", answer.body());
        }
        return ascii(masked(JSON.writeValueAsString(sorted(record))));
    }

    /** The members in the order of their names, as an answer's order says nothing. */
    private static JsonNode sorted(final JsonNode node) {
        if (node.isArray()) {
            final ArrayNode list = JSON.createArrayNode();
            node.forEach(each -> list.add(sorted(each)));
            return list;
        }
        if (!node.isObject()) {
            return node;
        }
        final ObjectNode object = JSON.createObjectNode();
        node.propertyNames().stream()
                .sorted()
                .forEach(name -> object.set(name, sorted(node.get(name))));
        return object;
    }

    /** The text with every other character escaped, half a surrogate pair among them. */
    private static String ascii(final String text) {
        final StringBuilder escaped = new StringBuilder();
        for (final char each : text.toCharArray()) {
            escaped.append(
                    each < 0x7F ? String.valueOf(each) : String.format("\\u%04X", (int) each));
        }
        return escaped.toString();
    }

    private static String masked(final String text) {
        String masked = text;
        for (final Map.Entry<Pattern, String> each : MASKED.entrySet()) {
            masked = each.getKey().matcher(masked).replaceAll(each.getValue());
        }
        return masked;
    }

    // ---- the bodies made from the good one ----

    private static List<Variant> variants(final Form form) throws Exception {
        final BodiesRig.World world = form.local() ? RIG.local() : RIG.world();
        final ObjectNode good = form.prepare().of(new Calls(world)).body();
        world.leave();
        final List<Variant> variants = new ArrayList<>();
        variants.add(new Variant(RequestBodiesCorpus.GOOD, JSON::writeValueAsString));
        variants.addAll(form.more());
        walk(good, List.of(), variants);
        leftOut(form, good, variants);
        bytes(good, variants);
        if (form.operation().contains("{project}")) {
            variants.add(sentTo("no JSON to an unknown project", body -> MARKER));
            variants.add(sentTo("a text to an unknown project", body -> "\"" + MARKER + "\""));
        }
        for (final String type : new String[] {null, "text/plain"}) {
            final String named = type == null ? "no content type" : "sent as " + type;
            variants.add(new Variant(named, JSON::writeValueAsBytes, type, null));
            variants.add(
                    new Variant(
                            named + ", no JSON",
                            body -> MARKER.getBytes(StandardCharsets.UTF_8),
                            type,
                            null));
        }
        variants.add(new Variant("no body", body -> ""));
        variants.add(new Variant("no JSON", body -> MARKER));
        variants.add(new Variant("cut off", body -> cut(JSON.writeValueAsString(body))));
        variants.add(new Variant("null", body -> "null"));
        variants.add(new Variant("a text", body -> "\"" + MARKER + "\""));
        variants.add(new Variant("a list", body -> "[\"" + MARKER + "\"]"));
        variants.add(
                new Variant(
                        "a second value after it",
                        body -> JSON.writeValueAsString(body) + " {\"" + MARKER + "\":1}"));
        variants.add(
                new Variant(
                        "nested too deep",
                        body ->
                                opened(body)
                                        + ",\""
                                        + MARKER
                                        + "\":"
                                        + "[".repeat(TOO_DEEP)
                                        + "]".repeat(TOO_DEEP)
                                        + "}"));
        for (final int size : SIZES) {
            variants.add(new Variant(size + " bytes", body -> padded(body, size)));
            variants.add(new Variant((size + 1) + " bytes", body -> padded(body, size + 1)));
        }
        final Set<String> names = new java.util.HashSet<>();
        variants.forEach(
                each -> assertThat(names.add(each.name())).as("%s once", each.name()).isTrue());
        return variants;
    }

    private static Variant sentTo(final String name, final Function<ObjectNode, String> sent) {
        final Variant json = new Variant(name, sent);
        return new Variant(name, json.sent(), json.type(), "no-such-project");
    }

    /** Each member the description names and the good body leaves out where it could stand. */
    private static void leftOut(
            final Form form, final ObjectNode good, final List<Variant> variants) {
        final Set<String> names = new java.util.HashSet<>();
        variants.forEach(each -> names.add(each.name()));
        for (final List<String> described : RequestMembers.of(form)) {
            final List<Object> at = RequestMembers.place(good, described);
            final String name = described.getLast();
            if (at == null || RequestBodiesCorpus.at(good, at).has(name)) {
                continue;
            }
            final List<Object> place = new ArrayList<>(at);
            place.add(name);
            final Map<String, JsonNode> others = new LinkedHashMap<>();
            others.put("null", JsonNodeFactory.instance.nullNode());
            others.put("a number", JsonNodeFactory.instance.numberNode(7));
            others.put("another text", JsonNodeFactory.instance.stringNode(MARKER));
            others.forEach(
                    (kind, value) -> {
                        final String fault = RequestBodiesCorpus.where(place) + kind;
                        if (!names.contains(fault)) {
                            variants.add(edited(fault, at, node -> node.set(name, value)));
                        }
                    });
        }
    }

    /** Bytes JSON does not take, or takes in one reading and not in another. */
    private static void bytes(final ObjectNode good, final List<Variant> variants) {
        final List<Object> place = words(good);
        final String in = place.isEmpty() ? "an unknown member" : where(place);
        final Map<String, byte[]> inside = new LinkedHashMap<>();
        inside.put("a broken UTF-8 sequence", new byte[] {(byte) 0xC3, 0x28});
        inside.put("a byte UTF-8 never has", new byte[] {(byte) 0xFF});
        inside.put("a raw control byte", new byte[] {0x01});
        inside.put("a raw newline", new byte[] {'\n'});
        inside.put("half a surrogate pair", "\\ud800".getBytes(StandardCharsets.US_ASCII));
        inside.forEach(
                (kind, bytes) ->
                        variants.add(
                                new Variant(
                                        kind + " in " + in,
                                        body -> within(body, place, bytes),
                                        "application/json",
                                        null)));
        variants.add(
                new Variant(
                        "a form feed between two tokens",
                        body -> "{\f" + JSON.writeValueAsString(body).substring(1)));
        variants.add(
                new Variant(
                        "a byte order mark before it",
                        body -> "\uFEFF" + JSON.writeValueAsString(body)));
        variants.add(
                new Variant(
                        "in UTF-16",
                        body -> JSON.writeValueAsString(body).getBytes(StandardCharsets.UTF_16BE),
                        "application/json",
                        null));
    }

    private static String where(final List<Object> place) {
        return String.join("/", place.stream().map(String::valueOf).toList());
    }

    /** The members that take a person's own words, of which the first a body has is broken. */
    private static final List<String> WORDS =
            List.of("title", "text", "comment", "reason", "words", "why", "detail", "name", "idea");

    /** The place of a text in the body, one of a person's words where it has one. */
    private static List<Object> words(final ObjectNode good) {
        final Map<List<Object>, String> texts = new LinkedHashMap<>();
        texts(good, List.of(), texts);
        for (final String name : WORDS) {
            for (final List<Object> place : texts.keySet()) {
                if (place.getLast().equals(name)) {
                    return place;
                }
            }
        }
        return texts.isEmpty() ? List.of() : texts.keySet().iterator().next();
    }

    private static void texts(
            final JsonNode node, final List<Object> at, final Map<List<Object>, String> texts) {
        final Map<Object, JsonNode> members = new LinkedHashMap<>();
        if (node.isArray()) {
            for (int index = 0; index < node.size(); index++) {
                members.put(index, node.get(index));
            }
        } else {
            node.properties().forEach(member -> members.put(member.getKey(), member.getValue()));
        }
        members.forEach(
                (step, value) -> {
                    final List<Object> place = new ArrayList<>(at);
                    place.add(step);
                    if (value.isString()) {
                        texts.put(place, value.asString());
                    } else if (value.isContainer()) {
                        texts(value, place, texts);
                    }
                });
    }

    private static byte[] within(
            final ObjectNode body, final List<Object> place, final byte[] bytes) {
        final String mark = "the bytes";
        if (place.isEmpty()) {
            body.put(MARKER, mark);
        } else {
            final Object last = place.getLast();
            final JsonNode holder =
                    RequestBodiesCorpus.at(body, place.subList(0, place.size() - 1));
            final String text =
                    (last instanceof final Integer index
                                            ? holder.get(index)
                                            : holder.get((String) last))
                                    .asString()
                            + mark;
            if (last instanceof final Integer index) {
                ((ArrayNode) holder).set(index, text);
            } else {
                ((ObjectNode) holder).put((String) last, text);
            }
        }
        final String[] parts = JSON.writeValueAsString(body).split(mark, 2);
        final java.io.ByteArrayOutputStream sent = new java.io.ByteArrayOutputStream();
        sent.writeBytes(parts[0].getBytes(StandardCharsets.UTF_8));
        sent.writeBytes(bytes);
        sent.writeBytes(parts[1].getBytes(StandardCharsets.UTF_8));
        return sent.toByteArray();
    }

    private static String cut(final String text) {
        return text.substring(0, text.length() - 1);
    }

    /** The body without its closing brace. */
    private static String opened(final ObjectNode body) {
        return cut(JSON.writeValueAsString(body));
    }

    /** The good body after as many blanks as make it that large. */
    private static String padded(final ObjectNode body, final int size) {
        final String text = JSON.writeValueAsString(body);
        return " ".repeat(size - text.getBytes(StandardCharsets.UTF_8).length) + text;
    }

    /** Adds each fault of the object at a place and of what lies in it. */
    private static void walk(
            final ObjectNode object, final List<Object> at, final List<Variant> variants) {
        final String where = RequestBodiesCorpus.where(at);
        variants.add(edited(where + "an unknown member", at, node -> node.put(MARKER, MARKER)));
        variants.add(
                doubled(
                        where + "an unknown member twice",
                        at,
                        MARKER,
                        node -> node.put(MARKER, MARKER)));
        int seen = 0;
        for (final Map.Entry<String, JsonNode> member : object.properties()) {
            if (!at.isEmpty()
                    && at.getLast().equals("seen")
                    && member.getKey().contains("#")
                    && seen++ > 0) {
                // One item's version is read as every other's.
                break;
            }
            final String name = member.getKey();
            final List<Object> place = new ArrayList<>(at);
            place.add(name);
            final String the = RequestBodiesCorpus.where(place);
            variants.add(edited(the + "left out", at, node -> node.remove(name)));
            variants.add(edited(the + "null", at, node -> node.putNull(name)));
            variants.add(doubled(the + "twice", at, name, node -> {}));
            others(member.getValue())
                    .forEach(
                            (kind, value) ->
                                    variants.add(
                                            edited(the + kind, at, node -> node.set(name, value))));
            inside(member.getValue(), place, variants);
        }
    }

    private static void inside(
            final JsonNode value, final List<Object> place, final List<Variant> variants) {
        if (value instanceof final ObjectNode object) {
            walk(object, place, variants);
        } else if (value instanceof final ArrayNode list && !list.isEmpty()) {
            // Each member an element names is read alike in every element, so the first that
            // names it stands for all.
            final List<Object> first = new ArrayList<>(place);
            first.add(0);
            final String the = RequestBodiesCorpus.where(first);
            final Map<String, JsonNode> others = new LinkedHashMap<>();
            others.put("null", JsonNodeFactory.instance.nullNode());
            others.putAll(others(list.get(0)));
            others.forEach(
                    (kind, other) ->
                            variants.add(
                                    new Variant(
                                            the + kind,
                                            body -> {
                                                ((ArrayNode) RequestBodiesCorpus.at(body, place))
                                                        .set(0, other);
                                                return JSON.writeValueAsString(body);
                                            })));
            inside(list.get(0), first, variants);
        }
    }

    /** Values of the types a member does not have, and for a text one that says nothing. */
    private static Map<String, JsonNode> others(final JsonNode value) {
        final JsonNodeFactory make = JsonNodeFactory.instance;
        final Map<String, JsonNode> others = new LinkedHashMap<>();
        if (value.isString()) {
            others.put("a number", make.numberNode(7));
            others.put("an object", make.objectNode().put(MARKER, MARKER));
            others.put("another text", make.stringNode(MARKER));
            return others;
        }
        others.put("a text", make.stringNode(MARKER));
        if (value.isBoolean()) {
            others.put("true as a text", make.stringNode("true"));
            others.put("a number", make.numberNode(1));
        } else if (value.isIntegralNumber()) {
            others.put(value + " as a text", make.stringNode(value.toString()));
            for (final String fraction : List.of(".0", ".5")) {
                others.put(value + fraction, DecimalNode.valueOf(new BigDecimal(value + fraction)));
            }
            others.put("past an int", make.numberNode(4294967297L));
            others.put(
                    "past a long",
                    make.numberNode(new java.math.BigInteger("9223372036854775808")));
        } else if (value.isArray()) {
            others.put("an object", make.objectNode().put(MARKER, MARKER));
        } else if (value.isObject()) {
            others.put("a list", make.arrayNode().add(MARKER));
        }
        return others;
    }

    private static Variant edited(
            final String name, final List<Object> at, final Consumer<ObjectNode> edit) {
        return new Variant(
                name,
                body -> {
                    edit.accept((ObjectNode) RequestBodiesCorpus.at(body, at));
                    return JSON.writeValueAsString(body);
                });
    }

    /** The body with a member of the object at a place written twice. */
    private static Variant doubled(
            final String name,
            final List<Object> at,
            final String member,
            final Consumer<ObjectNode> edit) {
        final String second = "the second";
        final Function<ObjectNode, String> sent =
                body -> {
                    final ObjectNode object = (ObjectNode) RequestBodiesCorpus.at(body, at);
                    edit.accept(object);
                    object.set(second, object.get(member));
                    return JSON.writeValueAsString(body)
                            .replace("\"" + second + "\":", JSON.writeValueAsString(member) + ":");
                };
        return new Variant(name, sent);
    }

    /** An answer of the running planner. */
    record Received(int status, HttpHeaders headers, String body) {}

    /** Calls the running planner about one project, as the window does. */
    static final class Calls {

        final BodiesRig.World world;

        Calls(final BodiesRig.World world) {
            this.world = world;
        }

        /** The path of an operation on the project, each id in it in its raw form. */
        String path(final String path, final String... ids) {
            String filled = "/projects/" + world.project + path;
            for (final String id : ids) {
                filled = filled.replaceFirst("\\{\\}", id.replace("#", "%23"));
            }
            return filled;
        }

        Received send(
                final String method,
                final String path,
                final @Nullable String type,
                final byte[] body)
                throws Exception {
            final PlannerClient.Answer answer =
                    new PlannerClient(
                                    RuntimeDirectories.read(RUNTIME).planner(),
                                    Duration.ofSeconds(30))
                            .call(
                                    new PlannerClient.Call(
                                            method, world.here(path), List.of(), type, body));
            return new Received(
                    answer.status(),
                    PersonCalls.headers(answer),
                    world.there(Sockets.text(answer)));
        }

        Received send(final String method, final String path, final String body) throws Exception {
            return send(
                    method,
                    path,
                    "application/json",
                    world.here(body).getBytes(StandardCharsets.UTF_8));
        }

        /** A call that makes ready what a body needs. */
        JsonNode ok(final String method, final String path, final Object body) throws Exception {
            final Received answer = send(method, path, body.toString());
            assertThat(answer.status())
                    .as("%s %s with %s: %s", method, path, body, answer.body())
                    .isBetween(200, 299);
            return JSON.readTree(answer.body().isEmpty() ? "{}" : answer.body());
        }

        JsonNode read(final String path) throws Exception {
            final Received answer = send("GET", path, null, new byte[0]);
            assertThat(answer.status()).as("%s: %s", path, answer.body()).isEqualTo(200);
            return JSON.readTree(answer.body());
        }
    }
}
