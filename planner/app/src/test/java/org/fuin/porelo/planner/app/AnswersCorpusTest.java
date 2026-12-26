package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.fuin.porelo.contracts.planner.PlanCalibration;
import org.fuin.porelo.contracts.planner.PlanLane;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.mock.http.MockHttpOutputMessage;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

/**
 * The planner's answers byte for byte, as the mock mode gives them over its socket, held against
 * recorded files: the order of the members, what is left out and what is written as {@code null},
 * the escapes and the numbers.
 *
 * <p>What differs between two runs is masked in the answer and in the file alike: a time keeps its
 * form with every digit written as 0, and a random id is one fixed id.
 */
class AnswersCorpusTest {

    static final Path CORPUS = Path.of("src/test/resources/corpus/answers");

    /** Set to write the files from the running mock instead of checking them. */
    static final String RECORD = "planner.answers.record";

    private static final String TEXTS = "texts.json";

    private static final tools.jackson.databind.json.JsonMapper JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();

    private static Path runtime;

    private static ConfigurableApplicationContext mock;

    @BeforeAll
    static void startInMockMode() throws IOException {
        runtime = RuntimeDirectories.create();
        mock =
                PlannerApplication.run(
                        "--planner.runtime-directory=" + runtime,
                        "--planner.log.base=" + runtime,
                        "--mock");
    }

    @AfterAll
    static void stop() throws IOException {
        mock.close();
        RuntimeDirectories.delete(runtime);
    }

    // Harm: the window, the screen or a task reads a member under another name, a null where none
    // was written, or a number or a text in another form, after the answers' writing changes.
    @Test
    void theAnswersAreTheRecordedBytes() throws Exception {
        final Map<String, String> answers = answers();

        if (Boolean.getBoolean(RECORD)) {
            MockAnswersTest.record(System.getenv(), CORPUS, answers);
            return;
        }
        for (final Map.Entry<String, String> answer : answers.entrySet()) {
            final String recorded =
                    Files.readString(CORPUS.resolve(answer.getKey()), StandardCharsets.UTF_8);
            if (answer.getKey().equals(TEXTS)) {
                // A writer may escape a character or send it as it is: the text read is what
                // counts.
                assertThat(JSON.readTree(answer.getValue()))
                        .as("%s, read", TEXTS)
                        .isEqualTo(JSON.readTree(recorded));
                continue;
            }
            assertThat(answer.getValue())
                    .as("%s; record it with -D%s=true", answer.getKey(), RECORD)
                    .isEqualTo(recorded);
        }
        try (Stream<Path> files = Files.list(CORPUS)) {
            assertThat(files.map(file -> file.getFileName().toString()).sorted().toList())
                    .as("the recorded files, none that is no longer asked for")
                    .containsExactlyElementsOf(answers.keySet().stream().sorted().toList());
        }
    }

    private static Map<String, String> answers() throws Exception {
        final Map<String, String> answers = new LinkedHashMap<>();
        final String project = "/projects/demo";
        get(answers, "workflow", project + "/workflow");
        get(answers, "stories", project + "/stories");
        get(answers, "stories-finished", project + "/stories/finished?after=2026-01-01");
        get(answers, "story", project + "/stories/ST294");
        get(answers, "story-issues", project + "/stories/ST294/issues");
        get(answers, "story-work", project + "/stories/ST294/work");
        get(answers, "outline", project + "/outline");
        get(answers, "issues-of-no-story", project + "/issues?story=none");
        get(answers, "issue", project + "/issues/B541");
        get(answers, "issue-parts", project + "/issues/B541/parts");
        get(answers, "issue-work", project + "/issues/B541/work");
        get(answers, "work", project + "/work");
        get(answers, "work-rules", project + "/work/rules");
        get(answers, "breaches", project + "/breaches");
        get(answers, "search", project + "/search?words=board");
        get(answers, "saves", project + "/saves");
        get(answers, "projects", "/projects");
        get(answers, "plans", "/plans");
        get(answers, "plans-of-a-project", project + "/plans");
        get(answers, "plan", project + "/plans/mock-plan");
        get(answers, "plan-placements", project + "/plans/mock-plan?placements=true");
        post(
                answers,
                "query",
                project + "/query",
                "{\"text\": \"SELECT id, title, state FROM stories ORDER BY id\"}");
        post(
                answers,
                "moves-preview",
                project + "/moves/preview",
                "{\"moves\": [{\"issue\": \"B542\", \"to\": \"Review\"}]}");
        get(answers, "problem-unknown-issue", project + "/issues/B1");
        get(answers, "problem-invalid-name", project + "/issues/porelo-store%20%237");
        get(answers, "problem-unknown-plan", project + "/plans/another-plan");
        post(
                answers,
                "problem-move-to-no-state",
                project + "/moves/preview",
                "{\"moves\": [{\"issue\": \"B542\", \"to\": \"Nowhere\"}]}");
        answers.put("event-board.txt", event(project + "/events", "board"));
        answers.put("event-work.txt", event(project + "/events", "work"));
        answers.put("event-plans.txt", event("/plans/events", "plans"));
        answers.put(TEXTS, texts());
        answers.put("numbers.json", numbers());
        return answers;
    }

    /** Every character of a text that a JSON writer may escape, and a few it must not change. */
    private static String texts() throws IOException {
        final StringBuilder characters = new StringBuilder();
        for (char c = 0; c < 0x100; c++) {
            characters.append(c);
        }
        characters.append("\u2028\u2029\ufeff\uffff\u20ac").appendCodePoint(0x1f600);
        return written(new PlanLane(characters.toString(), 0));
    }

    private static String numbers() throws IOException {
        final StringBuilder lines = new StringBuilder();
        for (final double factor :
                new double[] {0.1, 1, 1.25, 10, 100, 1.0 / 3, 0.001, 0.0001, 1e7, 1.5e10}) {
            lines.append(
                            written(
                                    new PlanCalibration(
                                            factor,
                                            PlanCalibration.SourceWords.MEASURED,
                                            Integer.MAX_VALUE,
                                            0)))
                    .append('\n');
        }
        return lines.toString();
    }

    /** An answer's body as the converter writes it that the planner's own answers go through. */
    @SuppressWarnings("unchecked")
    private static String written(final Object answer) throws IOException {
        final List<HttpMessageConverter<?>> converters =
                mock.getBean(RequestMappingHandlerAdapter.class).getMessageConverters();
        for (final HttpMessageConverter<?> converter : converters) {
            if (converter.canWrite(answer.getClass(), MediaType.APPLICATION_JSON)) {
                final MockHttpOutputMessage out = new MockHttpOutputMessage();
                ((HttpMessageConverter<Object>) converter)
                        .write(answer, MediaType.APPLICATION_JSON, out);
                return out.getBodyAsString(StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("no converter writes " + answer.getClass());
    }

    private static void get(final Map<String, String> answers, final String name, final String path)
            throws Exception {
        answers.put(name + ".txt", answer("GET", path, null));
    }

    private static void post(
            final Map<String, String> answers,
            final String name,
            final String path,
            final String body)
            throws Exception {
        answers.put(name + ".txt", answer("POST", path, body));
    }

    /** The status, the content type and the body as they were sent, one per line. */
    private static String answer(
            final String method, final String path, final @Nullable String body) throws Exception {
        final HttpResponse<String> answer =
                PersonCalls.call(
                                RuntimeDirectories.read(runtime),
                                method,
                                path,
                                body == null ? null : "application/json",
                                body)
                        .send();
        return masked(
                answer.statusCode()
                        + "\n"
                        + answer.headers().firstValue("Content-Type").orElse("no content type")
                        + "\n"
                        + answer.body());
    }

    /** The lines of a stream's first event of a name, as they were sent. */
    private static String event(final String path, final String name) throws Exception {
        final HttpResponse<Stream<String>> stream =
                PersonCalls.stream(RuntimeDirectories.read(runtime), path);
        try (Stream<String> lines = stream.body()) {
            final CompletableFuture<String> event =
                    CompletableFuture.supplyAsync(
                            () ->
                                    String.join(
                                            "\n",
                                            lines.dropWhile(line -> !line.equals("event:" + name))
                                                    .takeWhile(line -> !line.isEmpty())
                                                    .toList()));
            return masked(event.get(20, TimeUnit.SECONDS));
        }
    }

    private static String masked(final String answer) {
        final String times =
                java.util.regex.Pattern.compile(
                                "\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d(:\\d\\d(\\.\\d+)?)?")
                        .matcher(answer)
                        .replaceAll(
                                time ->
                                        time.group()
                                                .replaceAll("\\.\\d+", ".0")
                                                .replaceAll("\\d", "0"));
        return times.replaceAll(
                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
                "00000000-0000-4000-8000-000000000001");
    }
}
