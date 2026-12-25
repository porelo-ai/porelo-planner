package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.fuin.porelo.planner.store.PlanningStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.ModelAndView;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The way of an attached file's body through the access check and the check of a save's key. */
class AttachmentUploadsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private Path runtime;

    private SocketFolder folder;

    /** What the project takes, or what a read of its board fails with. */
    private AttachmentUploads.Limits limits = project -> Optional.of(Attaching.LIMITS.attach());

    private AccessFilter filter;

    @BeforeEach
    void open() throws IOException {
        runtime = RuntimeDirectories.create();
        folder = SocketFolder.open(runtime.toString());
        filter =
                new AccessFilter(
                        PlannerRun.random(),
                        Clock.systemUTC(),
                        TaskVerifier.none("a test"),
                        Attaching.operations(),
                        new AttachmentUploads(
                                project -> limits.of(project),
                                folder.transfers()::lend,
                                (request, response, handler, failure) -> {
                                    if (!(failure instanceof final Refusal refusal)) {
                                        return null;
                                    }
                                    try {
                                        AccessFilter.problem(
                                                response,
                                                refusal.status().value(),
                                                refusal.name(),
                                                String.valueOf(refusal.getMessage()),
                                                refusal.parameters());
                                    } catch (final IOException impossible) {
                                        throw new IllegalStateException(impossible);
                                    }
                                    return new ModelAndView();
                                }),
                        CertifiedCalls.PASSED);
    }

    @AfterEach
    void close() throws IOException {
        folder.close();
        RuntimeDirectories.delete(runtime);
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "none",
            value = {
                "none, type=video/mp4, 411, AttachmentRefused",
                "none, type=application/zip, 411, AttachmentRefused",
                "5, type=application/zip, 415, AttachmentTypeRefused",
                "99999999, type=application/zip, 415, AttachmentTypeRefused",
                "5, none, 415, AttachmentTypeRefused",
                "5, name=film, 415, AttachmentTypeRefused",
                "5, name=a.zip, 415, AttachmentTypeRefused",
                "5, name=a.png&type=application/zip, 415, AttachmentTypeRefused",
                "5, type=image/png&type=video/mp4, 422, AttachmentRefused",
                "5, name=a.png&type=, 422, AttachmentRefused",
                "5, type=image/png;a=b, 422, AttachmentRefused",
                "5, type=%zz, 422, AttachmentRefused",
                "11, name=a.PNG, 413, AttachmentTooLarge",
                "25000001, type=video/webm, 413, AttachmentTooLarge",
                "11, type=image/png, 413, AttachmentTooLarge",
                "25000001, type=video/mp4, 413, AttachmentTooLarge"
            })
    void aRefusalComesBeforeAByteIsReadOrAFileIsMadeAndClosesTheConnection(
            final @Nullable Long length,
            final @Nullable String query,
            final int status,
            final String name)
            throws Exception {
        // Harm: a file nobody takes fills the runtime directory, or the server takes in a body
        // nobody reads before the caller learns why.
        final Body body = new Body(100);
        final MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(
                request(PlannerSocket.PLANNER, body, length == null ? -1 : length, query),
                response,
                none());

        assertRefused(response, status, name);
        assertThat(body.read).as("the bytes read").isZero();
    }

    @Test
    void aRefusedTypeNamesTheTypesTakenAndARefusedSizeItsLimit() throws Exception {
        // Harm: the person cannot tell what file would be taken instead.
        final JsonNode type = refused(5, "type=application%2Fzip").path("parameters");
        assertThat(type.path("contentType").asString()).isEqualTo("application/zip");
        assertThat(type.path("allowed").toString())
                .isEqualTo("[\"Video/WebM\",\"image/png\",\"image/svg+xml\",\"video/mp4\"]");
        assertThat(refused(5, "name=film").at("/parameters/contentType").asString())
                .as("the type of a file nothing tells one of")
                .isEmpty();
        final JsonNode size = refused(11, "type=image/svg%2Bxml").path("parameters");
        assertThat(size.path("contentType").asString()).isEqualTo("image/svg+xml");
        assertThat(size.path("limit").isIntegralNumber()).as("the limit as a number").isTrue();
        assertThat(size.path("limit").asLong()).isEqualTo(Attaching.PNG);
        assertThat(refused(Attaching.WEBM, "type=video/webm").at("/parameters/limit").asLong())
                .as("the planner's own bound, below the tracker's")
                .isEqualTo(25_000_000);
    }

    @Test
    void aRefusedFormOfACallNamesItsReasonAlone() throws Exception {
        // Harm: the window cannot tell a file without a length from one whose type is misspelled.
        assertThat(refused(-1, "type=image/png").path("parameters").toString())
                .isEqualTo("{\"reason\":\"length\"}");
        assertThat(refused(5, "type=png").path("parameters").toString())
                .isEqualTo("{\"reason\":\"type\"}");
        final MockHttpServletResponse ended = new MockHttpServletResponse();
        filter.doFilter(
                request(PlannerSocket.PLANNER, new Body(4), 5, "type=image/png"), ended, none());
        assertThat(JSON.readTree(ended.getContentAsByteArray()).path("parameters").toString())
                .isEqualTo("{\"reason\":\"length\"}");
    }

    @ParameterizedTest
    @CsvSource({
        "name=a.png, image/png",
        "name=Two%20words.PNG, image/png",
        "name=a.png&type=IMAGE/SVG%2BXML, image/svg+xml",
        "type=video/webm, Video/WebM"
    })
    void theTypeIsTheOneGivenOrElseTheOneTheNameTells(final String query, final String type)
            throws Exception {
        // Harm: a file the tracker takes is refused, or goes up as another type than it was
        // judged by.
        final List<String> types = new ArrayList<>();
        filter.doFilter(
                request(PlannerSocket.PLANNER, new Body(5), 5, query),
                new MockHttpServletResponse(),
                (request, response) ->
                        types.add(AttachedFile.of((HttpServletRequest) request).type()));
        assertThat(types)
                .as("the type handed on, as the tracker declares it")
                .containsExactly(type);
    }

    @Test
    void aProjectThatTakesNoFileOrCannotBeReadRefusesBeforeAByteIsRead() throws Exception {
        // Harm: a file is taken in for a project that is not there or can do nothing with it.
        final Body body = new Body(5);
        limits = project -> Optional.empty();
        final MockHttpServletResponse without = new MockHttpServletResponse();
        filter.doFilter(request(PlannerSocket.PLANNER, body, 5, "type=image/png"), without, none());
        assertRefused(without, 501, "NotOffered");

        limits =
                project -> {
                    throw new Refusal(
                            "NoSuchProject",
                            HttpStatus.NOT_FOUND,
                            "Not planned: " + project,
                            java.util.Map.of("project", project));
                };
        final MockHttpServletResponse unknown = new MockHttpServletResponse();
        filter.doFilter(request(PlannerSocket.PLANNER, body, 5, "type=image/png"), unknown, none());
        assertRefused(unknown, 404, "NoSuchProject");
        assertThat(unknown.getContentAsString()).as("the project asked").contains("alpha");
        assertThat(body.read).as("the bytes read").isZero();
    }

    @Test
    void aTasksCallIsRefusedForItsMarkBeforeAByteIsRead() throws Exception {
        // Harm: a task sends files out without a permission for it.
        final JsonNode vector = TaskVectors.vector();
        final JsonNode sent = vector.get("request");
        final AccessFilter tasks =
                new AccessFilter(
                        TaskVectors.run(vector.get("runHex").asString()),
                        Clock.fixed(
                                java.time.Instant.ofEpochSecond(
                                        Long.parseLong(sent.get("time").asString())),
                                java.time.ZoneOffset.UTC),
                        TaskVerifier.none("never asked"),
                        Attaching.operations());
        final Body body = new Body(5);
        final MockHttpServletRequest request =
                request(PlannerSocket.TASKS, body, 5, "type=image/png");
        final String header = vector.get("header").asString();
        request.addHeader(TaskSignature.HEADER, header.substring(header.indexOf(": ") + 2));
        final MockHttpServletResponse response = new MockHttpServletResponse();
        tasks.doFilter(request, response, none());

        assertRefused(response, 403, "NotForAgents");
        assertThat(body.read).as("the bytes read").isZero();
    }

    @Test
    void aCallNobodyMayMakeClosesTheConnectionToo() throws Exception {
        // Harm: the server takes in a stranger's file before it lets go of the connection.
        final MockHttpServletRequest unsigned =
                request(PlannerSocket.TASKS, new Body(5), 5, "type=image/png");
        final MockHttpServletRequest elsewhere =
                request(PlannerSocket.PLANNER, new Body(5), 5, "type=image/png");
        elsewhere.addHeader("Host", "evil.example");
        final MockHttpServletRequest unmarked =
                request(PlannerSocket.PLANNER, new Body(5), 5, "type=image/png");
        unmarked.removeAttribute(PlannerSocket.ATTRIBUTE);
        for (final MockHttpServletRequest each : List.of(unsigned, elsewhere, unmarked)) {
            final MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(each, response, none());
            assertThat(response.getStatus()).as("the status").isEqualTo(401);
            assertThat(response.getHeader("Connection")).as("the connection").isEqualTo("close");
        }
    }

    @Test
    void theRestOfTheCallFindsTheWholeFileForItsAccountAloneAndItIsGoneAfterwards()
            throws Exception {
        // Harm: a file changed on its way, one another account reads, or one that stays.
        final List<String> seen = new ArrayList<>();
        final MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(
                request(PlannerSocket.PLANNER, new Body(20), 10, "name=a&type=image/png"),
                response,
                (request, answer) -> {
                    final AttachedFile file = AttachedFile.of((HttpServletRequest) request);
                    seen.add(Files.readString(file.path()));
                    seen.add(file.type());
                    seen.add(
                            PosixFilePermissions.toString(
                                    Files.getPosixFilePermissions(file.path())));
                    seen.add("body " + request.getInputStream().readAllBytes().length);
                    seen.add("length " + request.getContentLengthLong());
                    seen.add(AccessFilter.caller((HttpServletRequest) request).name());
                });
        assertThat(seen)
                .as("the bytes the length names and no more, the type, the mode, the empty body")
                .containsExactly(
                        "xxxxxxxxxx",
                        "image/png",
                        "rw-------",
                        "body 0",
                        "length 0",
                        Caller.WINDOW.name());
        assertThat(response.getHeader("Connection")).as("a taken file's connection").isNull();
        assertThat(left()).as("the files left").isEmpty();
    }

    @Test
    void aShortBodyIsRefusedAndNoFileIsLeftHoweverACallEnds() throws Exception {
        // Harm: half a file is attached as a whole one, or failed calls fill the folder.
        for (final Body ending : List.of(new Body(4), new Body(4, true))) {
            final MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(
                    request(PlannerSocket.PLANNER, ending, 5, "type=image/png"), response, none());
            assertRefused(response, 422, "AttachmentRefused");
        }

        // More often than files are lent at once, so a place never given back shows as Busy.
        for (int call = 0; call <= TransferFolder.MOST; call++) {
            assertThatThrownBy(
                            () ->
                                    filter.doFilter(
                                            request(
                                                    PlannerSocket.PLANNER,
                                                    new Body(5),
                                                    5,
                                                    "type=image/png"),
                                            new MockHttpServletResponse(),
                                            (request, response) -> {
                                                throw new ServletException("broken");
                                            }))
                    .as("a call whose rest fails")
                    .hasMessage("broken");
            assertThat(left()).as("the files left after a broken call").isEmpty();
        }
    }

    @Test
    void theFifthTransferIsBusyUntilOneEnds() throws Exception {
        // Harm: many files at once fill the runtime directory, which lies in memory.
        final List<TransferFolder.Transfer> lent = new ArrayList<>();
        for (int each = 0; each < 4; each++) {
            lent.add(folder.transfers().lend());
        }
        assertThat(lent.getFirst().path()).as("a lent path no file stands at").doesNotExist();
        final Body body = new Body(5);
        final MockHttpServletResponse busy = new MockHttpServletResponse();
        filter.doFilter(request(PlannerSocket.PLANNER, body, 5, "type=image/png"), busy, none());
        assertRefused(busy, 503, "Busy");
        assertThat(body.read).as("the bytes read").isZero();

        // A fetch's file, which another writes at the path lent; closed twice it frees one place.
        Files.writeString(lent.getFirst().path(), "fetched");
        lent.getFirst().close();
        lent.getFirst().close();
        assertThat(left()).as("the files left").isEmpty();
        final int[] served = {0};
        filter.doFilter(
                request(PlannerSocket.PLANNER, body, 5, "type=image/png"),
                new MockHttpServletResponse(),
                (request, response) -> served[0]++);
        assertThat(served[0]).as("the calls served once one ended").isOne();
        lent.add(folder.transfers().lend());
        assertThatThrownBy(() -> folder.transfers().lend()).isInstanceOf(Refusal.class);
        lent.forEach(TransferFolder.Transfer::close);
    }

    @Test
    void theCheckOfASavesKeyPassesAnAttachedFileUnread() throws Exception {
        // Harm: every file is read whole into memory to look for a key it never has.
        final Body body = new Body(5);
        final MockHttpServletRequest request =
                request(PlannerSocket.PLANNER, body, 5, "type=image/png");
        request.setAttribute(
                AttachedFile.ATTRIBUTE, new AttachedFile(runtime.resolve("file"), "image/png"));
        final List<Object> passed = new ArrayList<>();
        new KeyedSaves(project -> HeldSaves.NONE, Duration.ofSeconds(1))
                .doFilter(
                        request, new MockHttpServletResponse(), (each, answer) -> passed.add(each));
        assertThat(passed).as("the request handed on").containsExactly(request);
        assertThat(body.read).as("the bytes read").isZero();
    }

    @Test
    void theLimitsAreTheOpenedStoresAndAnUnknownProjectFailsAsAReadOfItsBoard() {
        // Harm: an unreadable or unknown project is told as one that takes no files.
        final boolean[] unreadable = {false};
        final PlanningStore mock = org.fuin.porelo.planner.app.mock.MockStore.fromClassPath();
        final PlanningStore store =
                (PlanningStore)
                        java.lang.reflect.Proxy.newProxyInstance(
                                PlanningStore.class.getClassLoader(),
                                new Class<?>[] {PlanningStore.class},
                                (proxy, method, arguments) -> {
                                    if (method.getName().equals("attachmentLimits")) {
                                        return Optional.of(Attaching.LIMITS);
                                    }
                                    if (method.getName().equals("board") && unreadable[0]) {
                                        throw new org.fuin.porelo.planner.store.StoreException.Busy(
                                                "alpha");
                                    }
                                    return method.invoke(mock, arguments);
                                });
        final TrackerProjects known =
                TestProjects.of((project, repository, branch) -> mock).tracker();
        // The store as given, without the wrapper the projects put around it.
        final BoardProjects projects =
                (BoardProjects)
                        java.lang.reflect.Proxy.newProxyInstance(
                                BoardProjects.class.getClassLoader(),
                                new Class<?>[] {BoardProjects.class},
                                (proxy, method, arguments) ->
                                        "alpha".equals(arguments[0])
                                                ? store
                                                : known.store((String) arguments[0]));
        final AttachmentUploads.Limits opened = AccessConfiguration.limits(projects);

        assertThat(opened.of("alpha")).contains(Attaching.LIMITS.attach());
        assertThatThrownBy(() -> opened.of("beta"))
                .isInstanceOfSatisfying(
                        Refusal.class,
                        refusal -> assertThat(refusal.name()).isEqualTo("NoSuchProject"));
        assertThatThrownBy(() -> opened.of("a%2Fb"))
                .isInstanceOfSatisfying(
                        Refusal.class,
                        refusal -> assertThat(refusal.name()).isEqualTo("InvalidName"));
        unreadable[0] = true;
        assertThatThrownBy(() -> opened.of("alpha"))
                .isInstanceOf(org.fuin.porelo.planner.store.StoreException.Busy.class);
    }

    /** The problem a call of a length and a query is refused with. */
    private JsonNode refused(final long length, final String query) throws Exception {
        final MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(
                request(PlannerSocket.PLANNER, new Body(length), length, query), response, none());
        return JSON.readTree(response.getContentAsByteArray());
    }

    private void assertRefused(
            final MockHttpServletResponse response, final int status, final String name)
            throws IOException {
        assertThat(response.getStatus()).as("the status").isEqualTo(status);
        assertThat(JSON.readTree(response.getContentAsByteArray()).path("title").asString())
                .as("the refusal")
                .isEqualTo(name);
        assertThat(response.getHeader("Connection")).as("the connection").isEqualTo("close");
        assertThat(left()).as("the files left").isEmpty();
    }

    private List<Path> left() throws IOException {
        try (Stream<Path> files = Files.list(folder.path().resolve("transfers"))) {
            return files.toList();
        }
    }

    /** A chain no call may reach. */
    private static FilterChain none() {
        return (request, response) -> {
            throw new AssertionError("The call was handed on");
        };
    }

    private static MockHttpServletRequest request(
            final PlannerSocket socket,
            final Body body,
            final long length,
            final @Nullable String query) {
        final MockHttpServletRequest request =
                new MockHttpServletRequest("POST", Attaching.PATH) {
                    @Override
                    public ServletInputStream getInputStream() {
                        return body;
                    }

                    @Override
                    public long getContentLengthLong() {
                        return length;
                    }
                };
        request.setQueryString(query);
        request.addHeader("Host", "localhost");
        request.addHeader("Content-Type", "application/octet-stream");
        request.setAttribute(PlannerSocket.ATTRIBUTE, socket);
        return request;
    }

    /** A body of some bytes that counts what is read, and ends or breaks off after them. */
    private static final class Body extends ServletInputStream {

        private final long length;

        private final boolean breaks;

        private long read;

        Body(final long length) {
            this(length, false);
        }

        Body(final long length, final boolean breaks) {
            this.length = length;
            this.breaks = breaks;
        }

        @Override
        public int read() throws IOException {
            if (read == length) {
                if (breaks) {
                    throw new IOException("the caller went away");
                }
                return -1;
            }
            read++;
            return "x".getBytes(StandardCharsets.US_ASCII)[0];
        }

        @Override
        public boolean isFinished() {
            return read == length;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(final ReadListener listener) {
            throw new UnsupportedOperationException("read blocking");
        }
    }
}
