package org.fuin.porelo.planner.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * An HTTP/1.1 client over one of the planner's Unix sockets: one connection per call, sent with
 * {@code Connection: close} and {@code Host: localhost}, its answer read framed by {@code
 * Content-Length} or chunked, or to the socket's close, at most {@value #MOST_ANSWER} bytes. It
 * neither retries nor follows a redirect, and reads no stream of events.
 *
 * <p>A call that wrote nothing fails as {@link NotConnected}, so the caller may try it again; one
 * that wrote a byte and got no whole answer fails as {@link NoAnswer}, and whether the planner took
 * it is unknown.
 */
public final class PlannerClient {

    /** The most bytes of an answer, its head and body together. */
    public static final int MOST_ANSWER = 16 * 1024 * 1024;

    /** The {@code Host} every call sends and a task signs. */
    public static final String HOST = "localhost";

    /** The headers the client writes itself, in lower case. */
    private static final Set<String> OWN_HEADERS =
            Set.of("host", "connection", "content-length", "content-type", "transfer-encoding");

    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    private static final Pattern TARGET = Pattern.compile("/[\\x21-\\x7e]*");

    private static final Pattern FIELD_VALUE = Pattern.compile("[\\x20-\\x7e\\t]*");

    private static final Pattern STATUS_LINE =
            Pattern.compile("HTTP/1\\.[01] ([1-5][0-9]{2})(?: .*)?");

    private static final byte[] HEAD_END = {'\r', '\n', '\r', '\n'};

    private final Path socket;

    private final Duration deadline;

    /**
     * A client of one socket.
     *
     * @param socket The socket, one of {@link PlannerSockets}.
     * @param deadline The time one call may take, from connecting to the answer's last byte.
     */
    public PlannerClient(final Path socket, final Duration deadline) {
        this.socket = socket;
        this.deadline = deadline;
    }

    /**
     * One call.
     *
     * @param call The call.
     * @return The planner's answer, whatever its status.
     * @throws NotConnected When nothing of the call was written.
     * @throws NoAnswer When a byte was written and no whole answer came.
     */
    public Answer call(final Call call) throws NotConnected, NoAnswer {
        final ByteBuffer request = ByteBuffer.wrap(request(call));
        final long end = System.nanoTime() + deadline.toNanos();
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
                Selector selector = Selector.open()) {
            connect(channel, selector, end);
            boolean written = false;
            try {
                while (request.hasRemaining()) {
                    if (channel.write(request) > 0) {
                        written = true;
                    } else {
                        await(channel, selector, SelectionKey.OP_WRITE, end, written);
                    }
                }
            } catch (final IOException failed) {
                if (!written) {
                    throw new NotConnected(
                            "the planner closed " + socket + " before the call", failed);
                }
                throw new NoAnswer(
                        NoAnswer.Reason.CLOSED,
                        "the planner closed " + socket + " during the call",
                        failed);
            }
            return read(channel, selector, end);
        } catch (final IOException failed) {
            throw new NotConnected("the planner's socket " + socket + " cannot be opened", failed);
        }
    }

    /**
     * The run's {@value PlannerSignature#RUN_BYTES} bytes, which {@code GET /run} answers on the
     * tasks' socket as {@code application/octet-stream}; a task's signature names their digest.
     *
     * @return The bytes.
     * @throws NotConnected When nothing of the call was written.
     * @throws NoAnswer When no whole answer came, or one that is not exactly 200 and {@value
     *     PlannerSignature#RUN_BYTES} bytes.
     */
    public byte[] run() throws NotConnected, NoAnswer {
        final Answer answer = call(new Call("GET", "/run", List.of(), null, new byte[0]));
        if (answer.status() != 200 || answer.body().length != PlannerSignature.RUN_BYTES) {
            throw new NoAnswer(
                    NoAnswer.Reason.MALFORMED,
                    "GET /run answered "
                            + answer.status()
                            + " with "
                            + answer.body().length
                            + " bytes, not 200 with "
                            + PlannerSignature.RUN_BYTES,
                    null);
        }
        return answer.body();
    }

    /**
     * The request's bytes, its own headers first; a caller's header that would split it is refused.
     */
    private static byte[] request(final Call call) {
        if (!TOKEN.matcher(call.method()).matches()) {
            throw new IllegalArgumentException("the method is no HTTP token");
        }
        if (!TARGET.matcher(call.target()).matches()) {
            throw new IllegalArgumentException("the target is no origin-form path");
        }
        final StringBuilder head = new StringBuilder();
        head.append(call.method()).append(' ').append(call.target()).append(" HTTP/1.1\r\n");
        head.append("Host: ").append(HOST).append("\r\n");
        head.append("Connection: close\r\n");
        final String contentType = call.contentType();
        if (contentType != null) {
            if (!FIELD_VALUE.matcher(contentType).matches()) {
                throw new IllegalArgumentException("the content type would split the request");
            }
            head.append("Content-Type: ").append(contentType).append("\r\n");
        }
        if (contentType != null || call.body().length > 0) {
            head.append("Content-Length: ").append(call.body().length).append("\r\n");
        }
        for (final Header header : call.headers()) {
            if (!TOKEN.matcher(header.name()).matches()
                    || OWN_HEADERS.contains(header.name().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException(
                        "the header " + header.name() + " is the client's own or no token");
            }
            if (!FIELD_VALUE.matcher(header.value()).matches()) {
                throw new IllegalArgumentException(
                        "the header " + header.name() + " would split the request");
            }
            head.append(header.name()).append(": ").append(header.value()).append("\r\n");
        }
        head.append("\r\n");
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(head.toString().getBytes(StandardCharsets.US_ASCII));
        bytes.writeBytes(call.body());
        return bytes.toByteArray();
    }

    private void connect(final SocketChannel channel, final Selector selector, final long end)
            throws NotConnected {
        try {
            channel.configureBlocking(false);
            if (!channel.connect(UnixDomainSocketAddress.of(socket))) {
                await(channel, selector, SelectionKey.OP_CONNECT, end, false);
                channel.finishConnect();
            }
        } catch (final NoAnswer timedOut) {
            throw new NotConnected(
                    "the planner's socket " + socket + " did not take the call in time", timedOut);
        } catch (final IOException failed) {
            throw new NotConnected("no planner listens on " + socket, failed);
        }
    }

    /** Waits until the channel is ready for an operation, or fails at the deadline. */
    private void await(
            final SocketChannel channel,
            final Selector selector,
            final int operation,
            final long end,
            final boolean written)
            throws IOException, NotConnected, NoAnswer {
        final long left = end - System.nanoTime();
        if (left <= 0) {
            if (!written) {
                throw new NotConnected(
                        "the planner's socket " + socket + " took no call in time", null);
            }
            throw new NoAnswer(
                    NoAnswer.Reason.TIMED_OUT,
                    "the planner did not answer within " + deadline,
                    null);
        }
        final SelectionKey key = channel.register(selector, operation);
        selector.select(Math.max(1, left / 1_000_000));
        selector.selectedKeys().clear();
        key.interestOps(0);
    }

    /** Reads the answer to the socket's close or to the end its length names. */
    private Answer read(final SocketChannel channel, final Selector selector, final long end)
            throws IOException, NotConnected, NoAnswer {
        final ByteArrayOutputStream read = new ByteArrayOutputStream();
        final ByteBuffer in = ByteBuffer.allocate(64 * 1024);
        int headEnd = -1;
        long complete = -1;
        while (complete < 0 || read.size() < complete) {
            in.clear();
            final int count;
            try {
                count = channel.read(in);
            } catch (final IOException failed) {
                throw new NoAnswer(
                        NoAnswer.Reason.CLOSED,
                        "the planner closed " + socket + " during its answer",
                        failed);
            }
            if (count < 0) {
                break;
            }
            if (count == 0) {
                await(channel, selector, SelectionKey.OP_READ, end, true);
                continue;
            }
            if (read.size() + count > MOST_ANSWER) {
                throw new NoAnswer(
                        NoAnswer.Reason.TOO_LARGE,
                        "the planner's answer passed " + MOST_ANSWER + " bytes",
                        null);
            }
            read.write(in.array(), 0, count);
            if (headEnd < 0) {
                headEnd = indexOf(read.toByteArray(), HEAD_END);
                if (headEnd >= 0) {
                    complete = completeAt(read.toByteArray(), headEnd);
                }
            }
        }
        final byte[] bytes = read.toByteArray();
        if (headEnd < 0) {
            throw new NoAnswer(
                    NoAnswer.Reason.CLOSED,
                    "the planner closed " + socket + " before its answer's head",
                    null);
        }
        return answer(bytes, headEnd);
    }

    /**
     * Where an answer of a known length ends, or -1 when it ends with the socket: a chunked one is
     * read to the close {@code Connection: close} asks for.
     */
    private static long completeAt(final byte[] bytes, final int headEnd) throws NoAnswer {
        final Head head = head(bytes, headEnd);
        if (head.bodiless()) {
            return headEnd + 4L;
        }
        if (head.chunked()) {
            return -1;
        }
        return head.length() < 0 ? -1 : headEnd + 4L + head.length();
    }

    private static Answer answer(final byte[] bytes, final int headEnd) throws NoAnswer {
        final Head head = head(bytes, headEnd);
        final byte[] rest = Arrays.copyOfRange(bytes, headEnd + 4, bytes.length);
        final byte[] body;
        if (head.bodiless()) {
            body = new byte[0];
        } else if (head.chunked()) {
            body = unchunked(rest);
        } else if (head.length() >= 0) {
            if (rest.length < head.length()) {
                throw new NoAnswer(
                        NoAnswer.Reason.CLOSED,
                        "the planner closed its answer before its length",
                        null);
            }
            body = Arrays.copyOf(rest, (int) head.length());
        } else {
            body = rest;
        }
        return new Answer(head.status(), head.headers(), body);
    }

    /** An answer's head as read. */
    private record Head(int status, List<Header> headers, long length, boolean chunked) {

        boolean bodiless() {
            return status / 100 == 1 || status == 204 || status == 304;
        }
    }

    private static Head head(final byte[] bytes, final int headEnd) throws NoAnswer {
        final String text = new String(bytes, 0, headEnd, StandardCharsets.ISO_8859_1);
        final String[] lines = text.split("\r\n", -1);
        final var status = STATUS_LINE.matcher(lines[0]);
        if (!status.matches()) {
            throw malformed("its status line");
        }
        final List<Header> headers = new ArrayList<>();
        long length = -1;
        boolean chunked = false;
        for (int i = 1; i < lines.length; i++) {
            final int colon = lines[i].indexOf(':');
            if (colon <= 0 || !TOKEN.matcher(lines[i].substring(0, colon)).matches()) {
                throw malformed("a header line");
            }
            final String name = lines[i].substring(0, colon);
            final String value = lines[i].substring(colon + 1).strip();
            headers.add(new Header(name, value));
            if (name.equalsIgnoreCase("Content-Length")) {
                final long given;
                try {
                    given = Long.parseLong(value);
                } catch (final NumberFormatException e) {
                    throw malformed("its Content-Length");
                }
                if (given < 0 || length >= 0 && length != given) {
                    throw malformed("its Content-Length");
                }
                length = given;
            } else if (name.equalsIgnoreCase("Transfer-Encoding")) {
                if (!value.equalsIgnoreCase("chunked")) {
                    throw malformed("its Transfer-Encoding");
                }
                chunked = true;
            }
        }
        if (chunked && length >= 0) {
            throw malformed("both a length and chunks");
        }
        return new Head(Integer.parseInt(status.group(1)), headers, length, chunked);
    }

    /** A chunked body joined; trailers are passed over. */
    private static byte[] unchunked(final byte[] rest) throws NoAnswer {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        int at = 0;
        while (true) {
            final int lineEnd = indexOf(rest, new byte[] {'\r', '\n'}, at);
            if (lineEnd < 0) {
                throw new NoAnswer(
                        NoAnswer.Reason.CLOSED,
                        "the planner closed its answer within a chunk",
                        null);
            }
            String size = new String(rest, at, lineEnd - at, StandardCharsets.ISO_8859_1);
            final int extension = size.indexOf(';');
            if (extension >= 0) {
                size = size.substring(0, extension);
            }
            final int length;
            try {
                length = Integer.parseInt(size.strip(), 16);
            } catch (final NumberFormatException e) {
                throw malformed("a chunk's size");
            }
            if (length < 0) {
                throw malformed("a chunk's size");
            }
            at = lineEnd + 2;
            if (length == 0) {
                return body.toByteArray();
            }
            if (rest.length - at < length + 2) {
                throw new NoAnswer(
                        NoAnswer.Reason.CLOSED,
                        "the planner closed its answer within a chunk",
                        null);
            }
            body.write(rest, at, length);
            at += length;
            if (rest[at] != '\r' || rest[at + 1] != '\n') {
                throw malformed("a chunk's end");
            }
            at += 2;
        }
    }

    private static int indexOf(final byte[] bytes, final byte[] part) {
        return indexOf(bytes, part, 0);
    }

    private static int indexOf(final byte[] bytes, final byte[] part, final int from) {
        outer:
        for (int i = from; i <= bytes.length - part.length; i++) {
            for (int j = 0; j < part.length; j++) {
                if (bytes[i + j] != part[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static NoAnswer malformed(final String what) {
        return new NoAnswer(
                NoAnswer.Reason.MALFORMED,
                "the planner's answer is no HTTP/1.1 answer: " + what,
                null);
    }

    /**
     * One header line.
     *
     * @param name Its name as sent or received.
     * @param value Its value.
     */
    public record Header(String name, String value) {}

    /**
     * A call. {@code Host}, {@code Connection} and {@code Content-Length} are the client's own and
     * refused in {@code headers}.
     *
     * @param method The method.
     * @param target The raw request target: the path, and {@code ?} and the raw query.
     * @param headers Further headers, such as {@link PlannerSignature#TASK_HEADER} or {@code
     *     Accept}.
     * @param contentType The {@code Content-Type}, or {@code null} without a body.
     * @param body The body's bytes, empty without one.
     */
    public record Call(
            String method,
            String target,
            List<Header> headers,
            @Nullable String contentType,
            byte[] body) {

        /** Copies the body and the list. */
        public Call {
            headers = List.copyOf(headers);
            body = body.clone();
        }

        /**
         * The body's bytes.
         *
         * @return A copy.
         */
        @Override
        public byte[] body() {
            return body.clone();
        }

        @Override
        public boolean equals(final @Nullable Object other) {
            return other instanceof Call that
                    && method.equals(that.method)
                    && target.equals(that.target)
                    && headers.equals(that.headers)
                    && Objects.equals(contentType, that.contentType)
                    && Arrays.equals(body, that.body);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * method.hashCode() + target.hashCode()) + Arrays.hashCode(body);
        }

        @Override
        public String toString() {
            return "Call[" + method + " " + target + "]";
        }
    }

    /**
     * The planner's answer.
     *
     * @param status Its status.
     * @param headers Its headers in the order received.
     * @param body Its body, unchunked.
     */
    public record Answer(int status, List<Header> headers, byte[] body) {

        /** Copies the body and the list. */
        public Answer {
            headers = List.copyOf(headers);
            body = body.clone();
        }

        /**
         * The body's bytes.
         *
         * @return A copy.
         */
        @Override
        public byte[] body() {
            return body.clone();
        }

        /**
         * Every value of a header, its name compared without case.
         *
         * @param name The header's name.
         * @return Its values in the order received.
         */
        public List<String> values(final String name) {
            return headers.stream()
                    .filter(header -> header.name().equalsIgnoreCase(name))
                    .map(Header::value)
                    .toList();
        }

        @Override
        public boolean equals(final @Nullable Object other) {
            return other instanceof Answer that
                    && status == that.status
                    && headers.equals(that.headers)
                    && Arrays.equals(body, that.body);
        }

        @Override
        public int hashCode() {
            return 31 * status + Arrays.hashCode(body);
        }

        @Override
        public String toString() {
            return "Answer[" + status + ", " + body.length + " bytes]";
        }
    }

    /** A call failed; nothing of an answer is known. */
    public abstract static sealed class CallFailed extends Exception
            permits NotConnected, NoAnswer {

        private static final long serialVersionUID = 1L;

        CallFailed(final String message, final @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /** No byte of the call was written: no socket, a refused connection, or the deadline. */
    public static final class NotConnected extends CallFailed {

        private static final long serialVersionUID = 1L;

        /**
         * A failure before the first byte.
         *
         * @param message What failed.
         * @param cause Its cause, or {@code null}.
         */
        public NotConnected(final String message, final @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /** A byte of the call was written and no whole answer came. */
    public static final class NoAnswer extends CallFailed {

        private static final long serialVersionUID = 1L;

        /** Why no answer came. */
        public enum Reason {
            /** The socket closed before the answer's end. */
            CLOSED,
            /** The deadline passed. */
            TIMED_OUT,
            /** The answer passed {@value PlannerClient#MOST_ANSWER} bytes. */
            TOO_LARGE,
            /** The answer is no HTTP/1.1 answer this client reads. */
            MALFORMED
        }

        /** Why. */
        private final Reason reason;

        /**
         * A failure after the first byte.
         *
         * @param reason Why.
         * @param message What failed.
         * @param cause Its cause, or {@code null}.
         */
        public NoAnswer(
                final Reason reason, final String message, final @Nullable Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        /**
         * Why.
         *
         * @return The reason.
         */
        public Reason reason() {
            return reason;
        }
    }
}
