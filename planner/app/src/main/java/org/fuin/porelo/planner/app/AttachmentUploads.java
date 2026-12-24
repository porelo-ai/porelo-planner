package org.fuin.porelo.planner.app;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Takes the body of the person's call that attaches a file: refused by its length, its type and its
 * size before a byte of it is read, then written piece by piece into a file lent for the call, so
 * no file is ever held whole in memory.
 */
final class AttachmentUploads {

    private static final Logger LOG = LoggerFactory.getLogger(AttachmentUploads.class);

    /** The query parameter that names the file's type. */
    private static final String TYPE = "type";

    /** The query parameter that names the file, whose ending tells a type not given. */
    private static final String NAME = "name";

    /** The most bytes of any file, whatever its type and whatever a tracker declares. */
    static final long MOST = 25_000_000;

    private static final int PIECE = 64 * 1024;

    /** What a project takes as attachments; bare numbers, since the access check knows no store. */
    @FunctionalInterface
    interface Limits {

        /**
         * Answers the types a project takes, each with the most bytes its tracker takes of one.
         *
         * @param project the project's name as the call's path gives it, not yet checked
         * @return the types, or empty where its store takes no file
         * @throws RuntimeException what a read of the project's board fails with
         */
        Optional<Map<String, Long>> of(String project);
    }

    /** The rest of a call, once its file is there. */
    @FunctionalInterface
    interface Rest {

        /**
         * Serves the call.
         *
         * @throws IOException as the filters behind throw it
         * @throws ServletException as the filters behind throw it
         */
        void serve() throws IOException, ServletException;
    }

    private final Limits limits;

    private final Supplier<TransferFolder.Transfer> transfers;

    private final HandlerExceptionResolver refusals;

    /**
     * Makes the uploads.
     *
     * @param limits what each project takes
     * @param transfers lends a file for one call, or refuses while too many are lent
     * @param refusals answers what a read of a board fails with as the controllers answer it
     */
    AttachmentUploads(
            final Limits limits,
            final Supplier<TransferFolder.Transfer> transfers,
            final HandlerExceptionResolver refusals) {
        this.limits = limits;
        this.transfers = transfers;
        this.refusals = refusals;
    }

    /**
     * The uploads of a planner whose projects take no file.
     *
     * @return them
     */
    static AttachmentUploads none() {
        return new AttachmentUploads(
                project -> Optional.empty(),
                () -> {
                    throw new IllegalStateException("No project takes a file");
                },
                (request, response, handler, refusal) -> null);
    }

    /**
     * Ends the connection with the answer, so the server does not first take in a body nobody
     * reads.
     *
     * @param response the answer, not yet begun
     */
    static void closes(final HttpServletResponse response) {
        response.setHeader("Connection", "close");
    }

    /**
     * Takes a call's file and serves the call with it, or refuses the call.
     *
     * @param request the person's request, its body unread
     * @param response its answer
     * @param project the project's name as the path gives it
     * @param rest the rest of the call, which finds the file as {@link AttachedFile}
     * @throws IOException as the rest throws it, or when a refusal cannot be written
     * @throws ServletException as the rest throws it
     */
    void take(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final String project,
            final Rest rest)
            throws IOException, ServletException {
        final long size = request.getContentLengthLong();
        if (size < 0) {
            refuse(
                    response,
                    HttpServletResponse.SC_LENGTH_REQUIRED,
                    "AttachmentRefused",
                    "The call names no Content-Length, which a file needs.",
                    Map.of("reason", "length"));
            return;
        }
        final Optional<Map<String, Long>> found;
        try {
            found = limits.of(project);
        } catch (final RuntimeException unread) {
            failed(request, response, project, unread);
            return;
        }
        if (found.isEmpty()) {
            refuse(
                    response,
                    HttpServletResponse.SC_NOT_IMPLEMENTED,
                    "NotOffered",
                    "This project takes no attachments.",
                    Map.of("project", project));
            return;
        }
        final String type = type(request.getQueryString());
        if (type == null) {
            refuse(
                    response,
                    HttpServletResponse.SC_UNPROCESSABLE_CONTENT,
                    "AttachmentRefused",
                    "The type given is not one plain type/subtype.",
                    Map.of("reason", TYPE));
            return;
        }
        final Map<String, Long> taken = found.get();
        final String declared =
                taken.keySet().stream()
                        .filter(each -> each.toLowerCase(Locale.ROOT).equals(type))
                        .findFirst()
                        .orElse(null);
        if (declared == null) {
            final List<String> allowed = taken.keySet().stream().sorted().toList();
            refuse(
                    response,
                    HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE,
                    "AttachmentTypeRefused",
                    "A file of this type is not taken; taken are "
                            + String.join(", ", allowed)
                            + ".",
                    Map.of("contentType", type, "allowed", allowed));
            return;
        }
        final long most = Math.min(MOST, taken.getOrDefault(declared, 0L));
        if (size > most) {
            refuse(
                    response,
                    HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                    "AttachmentTooLarge",
                    "The file has " + size + " bytes; at most " + most + " are taken of its type.",
                    Map.of("contentType", type, "limit", most));
            return;
        }
        final TransferFolder.Transfer transfer;
        try {
            transfer = transfers.get();
        } catch (final RuntimeException busy) {
            failed(request, response, project, busy);
            return;
        }
        try (transfer) {
            if (received(request, response, project, size, transfer)) {
                request.setAttribute(
                        AttachedFile.ATTRIBUTE, new AttachedFile(transfer.path(), declared));
                rest.serve();
            }
        }
    }

    /** Writes the whole body into the file, or refuses the call and answers false. */
    private boolean received(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final String project,
            final long size,
            final TransferFolder.Transfer transfer)
            throws IOException, ServletException {
        long left = size;
        try (OutputStream file = transfer.create()) {
            final InputStream body = request.getInputStream();
            final byte[] piece = new byte[PIECE];
            while (left > 0) {
                final int count = read(body, piece, (int) Math.min(PIECE, left));
                if (count < 0) {
                    break;
                }
                file.write(piece, 0, count);
                left -= count;
            }
        } catch (final IOException unwritten) {
            failed(
                    request,
                    response,
                    project,
                    new UncheckedIOException("A file in transfer cannot be written", unwritten));
            return false;
        }
        if (left > 0) {
            refuse(
                    response,
                    HttpServletResponse.SC_UNPROCESSABLE_CONTENT,
                    "AttachmentRefused",
                    "The file ended " + left + " bytes before its Content-Length.",
                    Map.of("reason", "length"));
            return false;
        }
        return true;
    }

    /** Reads a piece; a connection that breaks ends the body as one that is closed does. */
    private static int read(final InputStream body, final byte[] piece, final int most) {
        try {
            return body.read(piece, 0, most);
        } catch (final IOException broken) {
            LOG.info("The body of a file broke off: {}", broken.getClass().getName());
            return -1;
        }
    }

    /**
     * The file's type in lower case: the one a query names, else the one the name's ending tells,
     * else empty; null for a type given that is not one plain type. Read from the query alone: the
     * request's own parameters could read the body.
     */
    private static @Nullable String type(final @Nullable String query) {
        final List<String> given = values(query, TYPE);
        if (!given.isEmpty()) {
            return given.size() == 1 && MediaTypes.plain(given.getFirst())
                    ? given.getFirst().toLowerCase(Locale.ROOT)
                    : null;
        }
        final List<String> names = values(query, NAME);
        final String told = names.size() == 1 ? MediaTypes.of(names.getFirst()) : null;
        return told == null ? "" : told;
    }

    /** The values a query gives a parameter, decoded. */
    private static List<String> values(final @Nullable String query, final String parameter) {
        return Stream.of((query == null ? "" : query).split("&"))
                .filter(each -> each.equals(parameter) || each.startsWith(parameter + "="))
                .map(
                        each ->
                                each.equals(parameter)
                                        ? ""
                                        : decoded(each.substring(parameter.length() + 1)))
                .toList();
    }

    private static String decoded(final String text) {
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (final IllegalArgumentException malformed) {
            return "";
        }
    }

    private static void refuse(
            final HttpServletResponse response,
            final int status,
            final String name,
            final String detail,
            final Map<String, ?> parameters)
            throws IOException {
        LOG.info("Refused a call: {} ({})", name, status);
        closes(response);
        AccessFilter.problem(response, status, name, detail, parameters);
    }

    /** Answers a failure ahead of the controllers as they would answer it. */
    private void failed(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final String project,
            final RuntimeException failure) {
        closes(response);
        // What a mapped call has, by which a refusal names its project.
        request.setAttribute(
                HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("project", project));
        if (refusals.resolveException(request, response, null, failure) == null) {
            throw failure;
        }
    }
}
