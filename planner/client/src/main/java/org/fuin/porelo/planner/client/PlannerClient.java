package org.fuin.porelo.planner.client;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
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
        throw new UnsupportedOperationException("porelo-planner#580 " + socket + deadline);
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
        throw new UnsupportedOperationException("porelo-planner#580");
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
