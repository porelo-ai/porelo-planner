package org.fuin.porelo.planner.app;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import javax.net.ssl.SSLSession;
import org.fuin.porelo.planner.client.PlannerSignature;
import org.jspecify.annotations.Nullable;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * Calls a test's planner as the person's programs do, over its person's socket, written apart from
 * the planner's own code.
 */
final class PersonCalls {

    private PersonCalls() {}

    /** A call ready to be sent. */
    record Call(
            RuntimeDirectories.Address address,
            String method,
            String path,
            @Nullable String type,
            @Nullable String body) {

        /**
         * Sends the call over the person's socket.
         *
         * @param headers Further headers, such as {@code Accept}.
         * @return The answer.
         */
        HttpResponse<String> send(final PlannerClient.Header... headers) throws Exception {
            final PlannerClient.Answer answer =
                    Sockets.call(address.planner(), method, path, type, body, headers);
            return response(answer.status(), headers(answer), Sockets.text(answer), path);
        }
    }

    /**
     * A call to the planner a test started.
     *
     * @param address The planner's sockets.
     * @param method The method.
     * @param path The path, with its query.
     * @param type The content type, or {@code null} for none.
     * @param body The body, or {@code null} for none.
     * @return The call.
     */
    static Call call(
            final RuntimeDirectories.Address address,
            final String method,
            final String path,
            final @Nullable String type,
            final @Nullable String body) {
        return new Call(address, method, path, type, body);
    }

    /**
     * Opens a project's changes stream over the person's socket.
     *
     * @param address The planner's sockets.
     * @param path The stream's path.
     * @return The stream's answer, its lines read as they come; closing them closes the connection.
     */
    static HttpResponse<Stream<String>> stream(
            final RuntimeDirectories.Address address, final String path) throws IOException {
        final SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            channel.connect(UnixDomainSocketAddress.of(address.planner()));
            channel.write(
                    java.nio.ByteBuffer.wrap(
                            ("GET "
                                            + path
                                            + " HTTP/1.1\r\nHost: localhost\r\n"
                                            + "Accept: text/event-stream\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII)));
            final InputStream in = Channels.newInputStream(channel);
            final String status = line(in);
            final Map<String, List<String>> headers = new LinkedHashMap<>();
            for (String header = line(in); !header.isEmpty(); header = line(in)) {
                final int colon = header.indexOf(':');
                headers.computeIfAbsent(
                                header.substring(0, colon).trim(), name -> new ArrayList<>())
                        .add(header.substring(colon + 1).trim());
            }
            final boolean chunked =
                    headers.getOrDefault("Transfer-Encoding", List.of()).stream()
                            .anyMatch(value -> value.toLowerCase(Locale.ROOT).contains("chunked"));
            final BufferedReader reader =
                    new BufferedReader(
                            new InputStreamReader(
                                    chunked ? new Chunked(in) : in, StandardCharsets.UTF_8));
            final Stream<String> lines =
                    reader.lines()
                            .onClose(
                                    () -> {
                                        try {
                                            channel.close();
                                        } catch (final IOException e) {
                                            throw new UncheckedIOException(e);
                                        }
                                    });
            return response(
                    Integer.parseInt(status.split(" ", 3)[1]),
                    HttpHeaders.of(headers, (name, value) -> true),
                    lines,
                    path);
        } catch (final IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /**
     * Marks a MockMvc request as come through the person's socket, as the server's mark does.
     *
     * @return The processor.
     */
    static RequestPostProcessor mvc() {
        return socket(PlannerSocket.PLANNER);
    }

    /**
     * Marks a MockMvc request as come through a socket, as the server's mark does.
     *
     * @param socket The socket.
     * @return The processor.
     */
    static RequestPostProcessor socket(final PlannerSocket socket) {
        return request -> {
            if (request.getHeader("Host") == null) {
                request.addHeader("Host", PlannerSignature.HOST);
            }
            request.setAttribute(PlannerSocket.ATTRIBUTE, socket);
            return request;
        };
    }

    static HttpHeaders headers(final PlannerClient.Answer answer) {
        final Map<String, List<String>> headers = new LinkedHashMap<>();
        for (final PlannerClient.Header header : answer.headers()) {
            headers.computeIfAbsent(header.name(), name -> new ArrayList<>()).add(header.value());
        }
        return HttpHeaders.of(headers, (name, value) -> true);
    }

    private static String line(final InputStream in) throws IOException {
        final ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int read = in.read(); read != '\n'; read = in.read()) {
            if (read < 0) {
                throw new IOException("the connection closed in the answer's head");
            }
            if (read != '\r') {
                line.write(read);
            }
        }
        return line.toString(StandardCharsets.US_ASCII);
    }

    private static <T> HttpResponse<T> response(
            final int status, final HttpHeaders headers, final T body, final String path) {
        final URI uri = URI.create("http://localhost" + path);
        return new HttpResponse<>() {
            @Override
            public int statusCode() {
                return status;
            }

            @Override
            public HttpRequest request() {
                return HttpRequest.newBuilder(uri).build();
            }

            @Override
            public Optional<HttpResponse<T>> previousResponse() {
                return Optional.empty();
            }

            @Override
            public HttpHeaders headers() {
                return headers;
            }

            @Override
            public T body() {
                return body;
            }

            @Override
            public Optional<SSLSession> sslSession() {
                return Optional.empty();
            }

            @Override
            public URI uri() {
                return uri;
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
    }

    /** The body of a chunked answer, read as its chunks come. */
    private static final class Chunked extends InputStream {

        private final InputStream in;

        private long left;

        private boolean ended;

        Chunked(final InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            final byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(final byte[] into, final int at, final int most) throws IOException {
            if (ended) {
                return -1;
            }
            if (left == 0) {
                final String size = line(in);
                left = Long.parseLong(size.split(";", 2)[0].trim(), 16);
                if (left == 0) {
                    ended = true;
                    return -1;
                }
            }
            final int read = in.read(into, at, (int) Math.min(most, left));
            if (read < 0) {
                ended = true;
                return -1;
            }
            left -= read;
            if (left == 0) {
                line(in);
            }
            return read;
        }
    }
}
