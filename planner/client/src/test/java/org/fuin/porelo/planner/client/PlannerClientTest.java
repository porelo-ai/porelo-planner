package org.fuin.porelo.planner.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The client speaks HTTP/1.1 over a Unix socket as the planner answers it, and says whether a
 * failed call may have reached the planner.
 */
class PlannerClientTest {

    private static final Duration DEADLINE = Duration.ofSeconds(5);

    @TempDir Path parent;

    private ServerSocketChannel server;

    private final AtomicReference<String> request = new AtomicReference<>("");

    /** Lets a server that holds its connection open end it, once the test is done. */
    private final CountDownLatch release = new CountDownLatch(1);

    private final List<CompletableFuture<Void>> served = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        release.countDown();
        if (server != null) {
            server.close();
        }
        for (final CompletableFuture<Void> each : served) {
            each.get(10, TimeUnit.SECONDS);
        }
    }

    // Harm: an answer of the planner read short or with its framing in the body.
    @Test
    void anAnswerWithItsLengthIsRead() throws Exception {
        final Path socket =
                serve(
                        answer(
                                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\n\r\n{\"a\":\"bc\"}\n"));

        final PlannerClient.Answer answer = client(socket).call(get("/projects"));

        assertThat(answer.status()).as("the status").isEqualTo(200);
        assertThat(text(answer)).as("the body").isEqualTo("{\"a\":\"bc\"}\n");
        assertThat(answer.values("content-type"))
                .as("a header found without its case")
                .containsExactly("application/json");
    }

    // Harm: a chunked answer, as Tomcat sends where it chooses, read with its chunk sizes.
    @Test
    void aChunkedAnswerIsReadWhole() throws Exception {
        final Path socket =
                serve(
                        answer(
                                "HTTP/1.1 404 \r\nTransfer-Encoding: chunked\r\n\r\n"
                                        + "5;ext=1\r\nhello\r\n7\r\n, world\r\n0\r\nTrailer: x\r\n\r\n"));

        final PlannerClient.Answer answer = client(socket).call(get("/x"));

        assertThat(answer.status()).as("a status with no reason phrase").isEqualTo(404);
        assertThat(text(answer)).as("the chunks joined").isEqualTo("hello, world");
    }

    // Harm: an answer that ends with the connection lost, or taken for none.
    @Test
    void anAnswerToTheSocketsCloseIsRead() throws Exception {
        final Path socket = serve(answer("HTTP/1.1 200 OK\r\n\r\nuntil the end"));

        assertThat(text(client(socket).call(get("/x"))))
                .as("the body up to the close")
                .isEqualTo("until the end");
    }

    // Harm: a caller's memory filled by an answer without end.
    @Test
    void anAnswerPastItsBoundIsNoAnswer() throws Exception {
        final Path socket =
                serve(
                        channel -> {
                            readRequest(channel);
                            write(
                                    channel,
                                    "HTTP/1.1 200 OK\r\nContent-Length: "
                                            + (PlannerClient.MOST_ANSWER + 1)
                                            + "\r\n\r\n");
                            final ByteBuffer block = ByteBuffer.allocate(64 * 1024);
                            try {
                                for (int sent = 0;
                                        sent <= PlannerClient.MOST_ANSWER;
                                        sent += block.capacity()) {
                                    block.clear();
                                    while (block.hasRemaining()) {
                                        channel.write(block);
                                    }
                                }
                            } catch (final IOException closedByTheClient) {
                                // The client stops reading at its bound.
                            }
                        });

        final PlannerClient.NoAnswer refused =
                catchThrowableOfType(
                        PlannerClient.NoAnswer.class, () -> client(socket).call(get("/x")));

        assertThat(refused).as("no answer").isNotNull();
        assertThat(refused.reason())
                .as("too large")
                .isEqualTo(PlannerClient.NoAnswer.Reason.TOO_LARGE);
    }

    // Harm: a call tried again although the planner may have taken it, or not tried although it
    // never left.
    @Test
    void aSocketNobodyListensOnIsNotConnected() throws Exception {
        final Path socket = parent.resolve("gone.sock");
        ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                .bind(UnixDomainSocketAddress.of(socket))
                .close();

        assertThat(
                        catchThrowableOfType(
                                PlannerClient.NotConnected.class,
                                () -> client(socket).call(get("/x"))))
                .as("a socket left behind by a stopped planner")
                .isNotNull();
        assertThat(
                        catchThrowableOfType(
                                PlannerClient.NotConnected.class,
                                () -> client(parent.resolve("none.sock")).call(get("/x"))))
                .as("no socket")
                .isNotNull();
    }

    // Harm: a call the planner may have taken reported as never sent.
    @Test
    void aSocketClosedAfterTheRequestIsNoAnswer() throws Exception {
        final Path socket = serve(PlannerClientTest::readRequest);

        final PlannerClient.NoAnswer refused =
                catchThrowableOfType(
                        PlannerClient.NoAnswer.class, () -> client(socket).call(get("/x")));

        assertThat(refused).as("no answer").isNotNull();
        assertThat(refused.reason()).as("closed").isEqualTo(PlannerClient.NoAnswer.Reason.CLOSED);
    }

    // Harm: a caller held for ever by a planner that never answers.
    @Test
    void aPlannerThatNeverAnswersIsNoAnswerAtTheDeadline() throws Exception {
        final Path socket =
                serve(
                        channel -> {
                            readRequest(channel);
                            held();
                        });

        final long start = System.nanoTime();
        final PlannerClient.NoAnswer refused =
                catchThrowableOfType(
                        PlannerClient.NoAnswer.class,
                        () -> new PlannerClient(socket, Duration.ofMillis(300)).call(get("/x")));

        assertThat(refused).as("no answer").isNotNull();
        assertThat(refused.reason())
                .as("timed out")
                .isEqualTo(PlannerClient.NoAnswer.Reason.TIMED_OUT);
        assertThat(Duration.ofNanos(System.nanoTime() - start))
                .as("ended near its deadline")
                .isLessThan(Duration.ofMillis(2500));
    }

    // Harm: a request the planner's checks refuse, or a signature made over another Host.
    @Test
    void aRequestCarriesItsHostItsLengthAndClose() throws Exception {
        final Path socket = serve(answer("HTTP/1.1 204 No Content\r\n\r\n"));
        final byte[] body = "{\"x\":1}".getBytes(StandardCharsets.UTF_8);

        final PlannerClient.Answer answer =
                client(socket)
                        .call(
                                new PlannerClient.Call(
                                        "POST",
                                        "/a?b=c",
                                        List.of(
                                                new PlannerClient.Header(
                                                        "Porelo-Task-Signature", "s")),
                                        "application/json",
                                        body));

        assertThat(answer.status()).as("no content").isEqualTo(204);
        assertThat(answer.body()).as("an empty body").isEmpty();
        assertThat(request.get())
                .as("the request as sent")
                .startsWith("POST /a?b=c HTTP/1.1\r\n")
                .contains("\r\nHost: localhost\r\n")
                .contains("\r\nConnection: close\r\n")
                .contains("\r\nContent-Type: application/json\r\n")
                .contains("\r\nContent-Length: 7\r\n")
                .contains("\r\nPorelo-Task-Signature: s\r\n")
                .endsWith("\r\n\r\n{\"x\":1}");
        assertThat(
                        catchThrowableOfType(
                                IllegalArgumentException.class,
                                () ->
                                        client(socket)
                                                .call(
                                                        new PlannerClient.Call(
                                                                "GET",
                                                                "/x",
                                                                List.of(
                                                                        new PlannerClient.Header(
                                                                                "host", "other")),
                                                                null,
                                                                new byte[0]))))
                .as("a Host of the caller's own")
                .isNotNull();
        assertThat(
                        catchThrowableOfType(
                                IllegalArgumentException.class,
                                () ->
                                        client(socket)
                                                .call(
                                                        new PlannerClient.Call(
                                                                "GET",
                                                                "/x",
                                                                List.of(
                                                                        new PlannerClient.Header(
                                                                                "X-A",
                                                                                "b\r\nX-B: c")),
                                                                null,
                                                                new byte[0]))))
                .as("a header that would split the request")
                .isNotNull();
    }

    // Harm: a task's signature made over bytes that are not the run's.
    @Test
    void theRunIsItsThirtyTwoBytes() throws Exception {
        final byte[] run = new byte[32];
        run[0] = 7;
        final ByteArrayOutputStream exact = new ByteArrayOutputStream();
        exact.writeBytes(
                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: 32\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
        exact.writeBytes(run);
        Path socket = serve(answer(exact.toByteArray()));
        assertThat(client(socket).run()).as("the run's bytes").isEqualTo(run);
        assertThat(request.get()).as("asked by GET /run").startsWith("GET /run HTTP/1.1\r\n");
        server.close();

        socket = serve(answer("HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nabc"));
        assertThat(catchThrowableOfType(PlannerClient.NoAnswer.class, client(socket)::run).reason())
                .as("an answer of another length")
                .isEqualTo(PlannerClient.NoAnswer.Reason.MALFORMED);
    }

    // Harm: an answer cut short taken as whole, so the caller acts on part of a board.
    @Test
    void anAnswerCutBeforeItsLengthOrItsLastChunkIsNoAnswer() throws Exception {
        assertThat(failure(answer("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nab")))
                .as("a body short of its length")
                .isEqualTo(PlannerClient.NoAnswer.Reason.CLOSED);
        assertThat(
                        failure(
                                answer(
                                        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                                                + "2\r\nok\r\n0\r\n")))
                .as("a last chunk without the line that ends the answer")
                .isEqualTo(PlannerClient.NoAnswer.Reason.CLOSED);
        assertThat(
                        failure(
                                answer(
                                        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                                                + "5\r\nok")))
                .as("a chunk cut short")
                .isEqualTo(PlannerClient.NoAnswer.Reason.CLOSED);
    }

    // Harm: a chunked answer whose server keeps the connection held until the deadline.
    @Test
    void aChunkedAnswerEndsAtItsLastChunkAndTrailersWithTheConnectionStillOpen() throws Exception {
        final Path socket =
                serve(
                        answerHeld(
                                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                                        + "2;x=y\r\nok\r\n1\r\n!\r\n0\r\nTrailer: t\r\n\r\n"));
        final PlannerClient.Answer answer = client(socket).call(get("/x"));
        assertThat(new String(answer.body(), StandardCharsets.UTF_8))
                .as("the chunks joined, the trailer passed over")
                .isEqualTo("ok!");
    }

    // Harm: a malformed or huge size read as a number, so a caller reads past its bound or fails
    // with an unchecked exception.
    @Test
    void aChunkOrLengthNoHttpNumberOrPastTheBoundIsRefused() throws Exception {
        final String chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n";
        assertThat(failure(answer(chunked + "7fffffff\r\nab")))
                .as("a chunk past the bound")
                .isEqualTo(PlannerClient.NoAnswer.Reason.TOO_LARGE);
        assertThat(failure(answer(chunked + "+5\r\nab")))
                .as("a signed chunk size")
                .isEqualTo(PlannerClient.NoAnswer.Reason.MALFORMED);
        assertThat(failure(answer(chunked + "1ffffffff\r\nab")))
                .as("a chunk size of nine digits")
                .isEqualTo(PlannerClient.NoAnswer.Reason.MALFORMED);
        assertThat(failure(answer("HTTP/1.1 200 OK\r\nContent-Length: +5\r\n\r\nabcde")))
                .as("a signed length")
                .isEqualTo(PlannerClient.NoAnswer.Reason.MALFORMED);
        assertThat(failure(answerHeld("HTTP/1.1 200 OK\r\nContent-Length: 9999999999\r\n\r\n")))
                .as("a length past the bound, refused before its body is waited for")
                .isEqualTo(PlannerClient.NoAnswer.Reason.TOO_LARGE);
        assertThat(
                        failure(
                                answer(
                                        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n"
                                                + "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n")))
                .as("two Transfer-Encoding lines")
                .isEqualTo(PlannerClient.NoAnswer.Reason.MALFORMED);
        assertThat(failure(answer("HTTP/1.1 200 OK\r\nX: a\u000bb\r\nContent-Length: 0\r\n\r\n")))
                .as("a control character in a header's value")
                .isEqualTo(PlannerClient.NoAnswer.Reason.MALFORMED);
    }

    // Harm: an interim answer taken as the planner's, or a bodiless one waited on to the deadline.
    @Test
    void anInterimHeadIsPassedOverAndABodilessAnswerEndsAtItsHead() throws Exception {
        Path socket =
                serve(
                        answer(
                                "HTTP/1.1 100 Continue\r\n\r\n"
                                        + "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"));
        final PlannerClient.Answer interim = client(socket).call(get("/x"));
        assertThat(interim.status()).as("the final status").isEqualTo(200);
        assertThat(interim.body())
                .as("the final body")
                .isEqualTo("ok".getBytes(StandardCharsets.US_ASCII));
        server.close();

        socket = serve(answerHeld("HTTP/1.1 304 Not Modified\r\nContent-Length: 10\r\n\r\n"));
        assertThat(client(socket).call(get("/x")).body()).as("a 304's body").isEmpty();
        server.close();

        socket = serve(answerHeld("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n"));
        assertThat(
                        client(socket)
                                .call(
                                        new PlannerClient.Call(
                                                "HEAD", "/x", List.of(), null, new byte[0]))
                                .body())
                .as("a HEAD's body")
                .isEmpty();
    }

    // Harm: a caller's header or value that splits the request or overrides the client's framing.
    @Test
    void aHeaderOrPartThatWouldSplitTheRequestIsRefusedBeforeConnecting() {
        final Path socket = parent.resolve("none.sock");
        for (final String own :
                List.of(
                        "Host",
                        "connection",
                        "Content-Length",
                        "Content-Type",
                        "Transfer-Encoding",
                        "Expect")) {
            assertThat(
                            catchThrowableOfType(
                                    IllegalArgumentException.class,
                                    () ->
                                            client(socket)
                                                    .call(
                                                            new PlannerClient.Call(
                                                                    "GET",
                                                                    "/x",
                                                                    List.of(
                                                                            new PlannerClient
                                                                                    .Header(
                                                                                    own, "v")),
                                                                    null,
                                                                    new byte[0]))))
                    .as("the client's own header %s", own)
                    .isNotNull();
        }
        for (final PlannerClient.Call split :
                List.of(
                        new PlannerClient.Call("GET\r\nX: y", "/x", List.of(), null, new byte[0]),
                        new PlannerClient.Call("GET", "/x\r\nX: y", List.of(), null, new byte[0]),
                        new PlannerClient.Call("GET", "/x", List.of(), "a\r\nX: y", new byte[0]),
                        new PlannerClient.Call(
                                "GET",
                                "/x",
                                List.of(new PlannerClient.Header("Accept", "a\nX: y")),
                                null,
                                new byte[0]))) {
            assertThat(
                            catchThrowableOfType(
                                    IllegalArgumentException.class,
                                    () -> client(socket).call(split)))
                    .as("a line break in %s", split)
                    .isNotNull();
        }
        assertThat(
                        catchThrowableOfType(
                                IllegalArgumentException.class,
                                () -> new PlannerClient(socket, Duration.ZERO)))
                .as("a deadline of nothing")
                .isNotNull();
    }

    // Harm: a task signing over the body of an error, taken as the run's bytes.
    @Test
    void aRunOfAnotherStatusIsMalformedEvenWithThirtyTwoBytes() throws Exception {
        final Path socket =
                serve(
                        answer(
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 32\r\n\r\n"
                                        + "x".repeat(32)));
        assertThat(catchThrowableOfType(PlannerClient.NoAnswer.class, client(socket)::run).reason())
                .as("a 404 of 32 bytes")
                .isEqualTo(PlannerClient.NoAnswer.Reason.MALFORMED);
    }

    private interface Serve {
        void on(SocketChannel channel) throws IOException;
    }

    private Path serve(final Serve serve) throws IOException {
        final Path socket = parent.resolve("p" + System.nanoTime() + ".sock");
        server =
                ServerSocketChannel.open(StandardProtocolFamily.UNIX)
                        .bind(UnixDomainSocketAddress.of(socket));
        final ServerSocketChannel listening = server;
        served.add(
                CompletableFuture.runAsync(
                        () -> {
                            try (SocketChannel channel = listening.accept()) {
                                serve.on(channel);
                            } catch (final IOException closed) {
                                // The test ended.
                            }
                        },
                        command -> Thread.ofVirtual().start(command)));
        return socket;
    }

    private Serve answer(final String text) {
        return answer(text.getBytes(StandardCharsets.UTF_8));
    }

    private Serve answer(final byte[] bytes) {
        return channel -> {
            request.set(readRequest(channel));
            final ByteBuffer out = ByteBuffer.wrap(bytes);
            while (out.hasRemaining()) {
                channel.write(out);
            }
        };
    }

    /** Answers and holds the connection open until the test ends, as a server that keeps it. */
    private Serve answerHeld(final String text) {
        final Serve answer = answer(text);
        return channel -> {
            answer.on(channel);
            held();
        };
    }

    private void held() {
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private PlannerClient.NoAnswer.Reason failure(final Serve serve) throws Exception {
        return failure(serve, get("/x"));
    }

    private PlannerClient.NoAnswer.Reason failure(final Serve serve, final PlannerClient.Call call)
            throws Exception {
        final Path socket = serve(serve);
        final PlannerClient.NoAnswer refused =
                catchThrowableOfType(PlannerClient.NoAnswer.class, () -> client(socket).call(call));
        server.close();
        assertThat(refused).as("no answer").isNotNull();
        return refused.reason();
    }

    /** Reads a request's head and the body its Content-Length names. */
    private static String readRequest(final SocketChannel channel) throws IOException {
        final ByteArrayOutputStream read = new ByteArrayOutputStream();
        final ByteBuffer in = ByteBuffer.allocate(4096);
        while (true) {
            final String text = read.toString(StandardCharsets.UTF_8);
            final int end = text.indexOf("\r\n\r\n");
            if (end >= 0) {
                final int length = length(text.substring(0, end));
                if (read.size() >= end + 4 + length) {
                    return text;
                }
            }
            in.clear();
            if (channel.read(in) < 0) {
                return text;
            }
            read.write(in.array(), 0, in.position());
        }
    }

    private static int length(final String head) {
        for (final String line : head.split("\r\n")) {
            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                return Integer.parseInt(line.substring(15).strip());
            }
        }
        return 0;
    }

    private static void write(final SocketChannel channel, final String text) throws IOException {
        final ByteBuffer out = ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII));
        while (out.hasRemaining()) {
            channel.write(out);
        }
    }

    private static PlannerClient client(final Path socket) {
        return new PlannerClient(socket, DEADLINE);
    }

    private static PlannerClient.Call get(final String target) {
        return new PlannerClient.Call("GET", target, List.of(), null, new byte[0]);
    }

    private static String text(final PlannerClient.Answer answer) {
        return new String(answer.body(), StandardCharsets.UTF_8);
    }
}
