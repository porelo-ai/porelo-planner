package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.AttachmentLimits;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.FetchedAttachment;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Takes;
import org.fuin.porelo.planner.store.TextEdit;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Files attached, fetched and taken out as a caller asks for them, over a store in memory. */
class AttachmentsEndpointTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String AT = "https://files.example.org/a/";

    private static final URI ITEM = URI.create("/projects/alpha/items/AB1/attachments");

    private static final AttachmentLimits LIMITS =
            new AttachmentLimits(
                    Map.of("image/png", 1000L, "video/mp4", 1000L),
                    20,
                    40,
                    List.of("image/png"),
                    List.of(AT),
                    "The file stays.");

    private final List<String> uploaded = new ArrayList<>();

    private final List<String> fetched = new ArrayList<>();

    private @Nullable AttachmentLimits limits = LIMITS;

    private String text = "Words.\n";

    private @Nullable RuntimeException refusesUpload;

    private @Nullable RuntimeException refusesText;

    private @Nullable RuntimeException refusesFetch;

    /** What the tracker answers a fetch with; null for a file it no longer has. */
    private @Nullable FetchedAttachment said = new FetchedAttachment("shot.png", "image/png");

    private int fetchedBytes = 5;

    private Path runtime;

    private SocketFolder folder;

    private ChangesRegistry changes;

    private MockMvc mvc;

    private Board board() {
        final Takes all = Takes.ALL;
        return new Board(
                new Revision("r" + text.hashCode()),
                new Workflow(List.of("Idea", "Finished"), List.of(), List.of("Finished")),
                List.of(new Story("ST1", "One", "Idea", "High", null, List.of(), text, null)),
                List.of(
                        new Issue(
                                        "AB1",
                                        "porelo-store",
                                        "One",
                                        "Idea",
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        text)
                                .withVersion(Version.of(text))),
                ProjectRepository.named(List.of("porelo-store")),
                List.of(),
                false,
                List.of(),
                List.of(),
                new Takes(
                        all.tracker(),
                        all.title(),
                        all.text(),
                        all.comment(),
                        all.children(),
                        all.blockers(),
                        all.labels(),
                        all.labelName(),
                        all.priorities(),
                        limits));
    }

    private final PlanningStore store =
            new PlanningStore() {
                @Override
                public Board board() {
                    return AttachmentsEndpointTest.this.board();
                }

                @Override
                public Board refresh() {
                    return board();
                }

                @Override
                public Board readAfter(final Set<String> targets) {
                    return board();
                }

                @Override
                public Board setText(
                        final Revision revision, final String id, final TextEdit edit) {
                    if (refusesText != null) {
                        throw refusesText;
                    }
                    text = BodySections.edited(id, text, edit);
                    return board();
                }

                @Override
                public Optional<AttachmentLimits> attachmentLimits() {
                    return Optional.ofNullable(limits);
                }

                @Override
                public String upload(
                        final String item,
                        final Path file,
                        final String name,
                        final String contentType) {
                    if (refusesUpload != null) {
                        throw refusesUpload;
                    }
                    uploaded.add(name + " " + contentType);
                    return AT + uploaded.size();
                }

                @Override
                public @Nullable FetchedAttachment fetch(
                        final String item, final String address, final Path into) {
                    fetched.add(address);
                    if (refusesFetch != null) {
                        throw refusesFetch;
                    }
                    if (said == null) {
                        return null;
                    }
                    try {
                        Files.write(into, new byte[fetchedBytes]);
                    } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    return said;
                }
            };

    @BeforeEach
    void serve() throws IOException {
        runtime = RuntimeDirectories.create();
        folder = SocketFolder.open(runtime.toString());
        final Projects projects = TestProjects.of((project, repository, branch) -> store);
        projects.put("alpha", "git@example.org:a/porelo-store.git", null);
        changes =
                new ChangesRegistry(
                        projects.tracker(),
                        Duration.ofHours(1),
                        Executors.newSingleThreadScheduledExecutor());
        mvc =
                MockMvcBuilders.standaloneSetup(
                                new AttachmentsController(
                                        new AttachmentsService(
                                                projects.tracker(),
                                                BoardService.of(
                                                        projects.tracker(),
                                                        changes,
                                                        CommandQueues.DIRECT,
                                                        Problems.ITEMS,
                                                        CallBudget.DEFAULT)),
                                        folder.transfers()))
                        .setMessageConverters(AnswerMvc.converters())
                        .setControllerAdvice(new Problems(projects.tracker()))
                        .build();
    }

    @AfterEach
    void close() throws IOException {
        changes.close();
        folder.close();
    }

    private MockHttpServletResponse call(final MockHttpServletRequestBuilder call)
            throws Exception {
        return mvc.perform(call).andReturn().getResponse();
    }

    private MockHttpServletResponse attach(final String name, final String type) throws Exception {
        final Path file = Files.createTempFile(runtime, "sent", "");
        Files.write(file, new byte[5]);
        return call(
                post(ITEM)
                        .queryParam("name", name)
                        .queryParam("version", Version.of(text).value())
                        .requestAttr(AttachedFile.ATTRIBUTE, new AttachedFile(file, type)));
    }

    private static JsonNode json(final MockHttpServletResponse answer) throws Exception {
        return JSON.readTree(answer.getContentAsString(StandardCharsets.UTF_8));
    }

    private static String problem(final MockHttpServletResponse answer) throws Exception {
        return answer.getStatus() + " " + json(answer).path("title").asString();
    }

    private static URI one(final String id, final String query) {
        return URI.create(ITEM + "/" + id + query);
    }

    private List<Path> inTransfer() throws IOException {
        try (Stream<Path> all = Files.walk(folder.path().resolve(TransferFolder.DIRECTORY))) {
            return all.filter(Files::isRegularFile).toList();
        }
    }

    @Test
    void aFileAttachedIsFetchedAndTakenOutByTheIdsAnswered() throws Exception {
        // Harm: a file is uploaded and nobody finds it, or the wrong one is taken out.
        final JsonNode first = json(attach("shot.png", "image/png"));
        final JsonNode second = json(attach("walk.mp4", "video/mp4"));

        assertThat(first.path("attachment").path("name").asString()).isEqualTo("shot.png");
        assertThat(second.path("attachment").path("url").asString()).isEqualTo(AT + 2);
        assertThat(second.path("attachment").path("place").asString()).isEqualTo("ATTACHMENTS");
        assertThat(second.path("versions").path("AB1").asString())
                .as("the version the next call names")
                .isEqualTo(Version.of(text).value());

        final String id = second.path("attachment").path("id").asString();
        said = new FetchedAttachment("walk.mp4", "video/mp4");
        final MockHttpServletResponse file = call(get(one(id, "")));
        assertThat(file.getStatus()).isEqualTo(200);
        assertThat(file.getContentAsByteArray()).hasSize(5);
        assertThat(fetched).as("the address the text holds").containsExactly(AT + 2);

        final MockHttpServletResponse removed =
                call(delete(one(id, "?version=" + Version.of(text).value())));
        assertThat(json(removed).path("fileStays").asBoolean()).isTrue();
        assertThat(text).contains(AT + 1).doesNotContain(AT + 2);
        assertThat(inTransfer()).as("files left in transfer").isEmpty();
    }

    @Test
    void nothingIsUploadedForAnItemThatChangedOrIsMissing() throws Exception {
        // Harm: a file nobody links lies at the tracker for good.
        final MockHttpServletRequestBuilder old =
                post(ITEM)
                        .queryParam("name", "a.png")
                        .queryParam("version", Version.of("old").value())
                        .requestAttr(
                                AttachedFile.ATTRIBUTE,
                                new AttachedFile(runtime.resolve("none"), "image/png"));
        assertThat(problem(call(old))).isEqualTo("409 ItemChanged");
        final MockHttpServletRequestBuilder missing =
                post(URI.create("/projects/alpha/items/AB9/attachments"))
                        .queryParam("name", "a.png")
                        .queryParam("version", Version.of(text).value())
                        .requestAttr(
                                AttachedFile.ATTRIBUTE,
                                new AttachedFile(runtime.resolve("none"), "image/png"));
        assertThat(problem(call(missing))).isEqualTo("404 NoSuchIssue");
        assertThat(uploaded).isEmpty();
    }

    @Test
    void nothingIsUploadedForATextThatCanTakeNoEntry() throws Exception {
        // Harm: each try leaves one more file at the tracker that nobody links and nobody can
        // delete.
        text = "## Attachments\n\nOne.\n\n## Attachments\n\nTwo.\n";
        assertThat(problem(attach("a.png", "image/png"))).isEqualTo("422 EditNotAllowed");
        assertThat(uploaded).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ".hidden", "a/b.png", "a\\b.png", "a\nb.png", "a\u202eb.png"})
    void aNameThatCouldMisleadIsRefusedBeforeTheUpload(final String name) throws Exception {
        // Harm: a file shown under one name is saved under another, or outside its folder.
        final MockHttpServletResponse answer = attach(name, "image/png");
        assertThat(problem(answer)).isEqualTo("422 AttachmentRefused");
        assertThat(json(answer).path("parameters").path("reason").asString()).isEqualTo("name");
        assertThat(uploaded).isEmpty();
    }

    @Test
    void aLineRefusedAfterTheUploadNamesWhereTheFileLies() throws Exception {
        // Harm: the person cannot reach a file that stands at the tracker unlinked.
        refusesText = new StoreException.Unreachable("porelo-store", "No route.");
        final MockHttpServletResponse answer = attach("a.png", "image/png");
        assertThat(problem(answer)).isEqualTo("504 Unreachable");
        assertThat(json(answer).path("parameters").path("uploaded").asString()).isEqualTo(AT + 1);
    }

    @Test
    void theTrackersRefusalOfAFileIsAnsweredInItsWords() throws Exception {
        // Harm: the person sends the same file again and again, not knowing what is wrong with it.
        refusesUpload = new StoreException.NotSavable("porelo-store", "The video has no sound.");
        final JsonNode answer = json(attach("a.mp4", "video/mp4"));
        assertThat(answer.path("title").asString()).isEqualTo("AttachmentRefused");
        assertThat(answer.path("parameters").path("reason").asString()).isEqualTo("tracker");
        assertThat(answer.path("detail").asString()).contains("The video has no sound.");
        assertThat(answer.path("parameters").has("uploaded")).isFalse();
    }

    @Test
    void theTrackersRefusalOfAFetchIsAnsweredInItsWords() throws Exception {
        // Harm: the caller is told a move on the board was refused, and never that the file opens
        // in a signed-in browser alone.
        final String id =
                json(attach("a.png", "image/png")).path("attachment").path("id").asString();
        refusesFetch =
                new StoreException.NotSavable("porelo-store", "Only a signed-in browser gets it.");
        final JsonNode answer = json(call(get(one(id, ""))));
        assertThat(answer.path("title").asString()).isEqualTo("AttachmentRefused");
        assertThat(answer.path("parameters").path("reason").asString()).isEqualTo("tracker");
        assertThat(answer.path("detail").asString()).contains("Only a signed-in browser gets it.");
    }

    @Test
    void anUnknownIdReachesNoTracker() throws Exception {
        // Harm: a caller has the planner fetch an address of its choice with the person's login.
        final String id =
                json(attach("a.png", "image/png")).path("attachment").path("id").asString();
        assertThat(problem(call(get(one("https%3A%2F%2Fevil.example", "")))))
                .isEqualTo("404 NoSuchAttachment");
        assertThat(fetched).isEmpty();
        said = null;
        assertThat(problem(call(get(one(id, ""))))).isEqualTo("404 NoSuchAttachment");
    }

    @Test
    void aFetchedFileOverItsLimitIsNotAnswered() throws Exception {
        // Harm: a file of any size is held for a caller that was told a limit.
        final String id =
                json(attach("a.png", "image/png")).path("attachment").path("id").asString();
        fetchedBytes = 21;
        final MockHttpServletResponse answer = call(get(one(id, "")));
        assertThat(problem(answer)).isEqualTo("413 AttachmentTooLarge");
        assertThat(json(answer).path("parameters").path("limit").asLong()).isEqualTo(20);
        assertThat(inTransfer()).as("files left in transfer").isEmpty();
    }

    @Test
    void whatTheTrackerSaysOfAFileCannotChangeItsAnswer() throws Exception {
        // Harm: a file's name or type adds a header, or has the caller open it as a page.
        final String id =
                json(attach("a.png", "image/png")).path("attachment").path("id").asString();
        said = new FetchedAttachment("../a\"\r\nX-Evil: 1.html", "text/html\r\nX-Evil: 1");
        final MockHttpServletResponse answer = call(get(one(id, "")));
        assertThat(answer.getStatus()).isEqualTo(200);
        assertThat(answer.getContentType()).isEqualTo("application/octet-stream");
        assertThat(answer.getHeader("Content-Disposition"))
                .startsWith("attachment;")
                .doesNotContain("/", "\r", "\n");
        assertThat(answer.getHeaderNames()).doesNotContain("X-Evil");
        assertThat(answer.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(answer.getHeader("Content-Location")).isEqualTo(AT + 1);
    }

    @Test
    void aLinkInTheItemsWordsIsNotTakenOut() throws Exception {
        // Harm: removing a file rewrites a sentence somebody wrote.
        text = "See [the log](" + AT + "7).\n";
        final String id = AttachmentViews.of(board(), text).getFirst().id();
        assertThat(problem(call(delete(one(id, "?version=" + Version.of(text).value())))))
                .isEqualTo("422 AttachmentInText");
        assertThat(text).contains(AT + "7");
    }

    @Test
    void aStoreThatTakesNoFilesOffersNone() throws Exception {
        // Harm: a call to a store without attachments ends as a fault of the planner.
        limits = null;
        assertThat(problem(attach("a.png", "image/png"))).isEqualTo("501 NotOffered");
        assertThat(problem(call(get(one("x", ""))))).isEqualTo("501 NotOffered");
        assertThat(problem(call(delete(one("x", "?version=" + Version.of(text).value())))))
                .isEqualTo("501 NotOffered");
        assertThat(problem(call(delete(one("x", ""))))).isEqualTo("400 InvalidName");
    }
}
