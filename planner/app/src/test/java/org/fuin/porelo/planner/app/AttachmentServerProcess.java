package org.fuin.porelo.planner.app;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;

/**
 * The planner's server on its sockets with both filters that read bodies, in a process of its own
 * so a test can bound its heap; what is attached is answered by its digest.
 */
final class AttachmentServerProcess {

    private AttachmentServerProcess() {}

    /**
     * Serves until its input ends.
     *
     * @param args the runtime directory and the server's base directory
     */
    public static void main(final String[] args) throws IOException {
        try (SocketFolder folder = SocketFolder.open(args[0])) {
            final TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
            factory.setBaseDirectory(Path.of(args[1]).toFile());
            new SocketListeners(folder).customize(factory);
            final FilterRegistrationBean<AccessFilter> access =
                    new FilterRegistrationBean<>(
                            new AccessFilter(
                                    PlannerRun.random(),
                                    Clock.systemUTC(),
                                    TaskVerifier.none("a test"),
                                    Attaching.operations(),
                                    new AttachmentUploads(
                                            project -> Optional.of(Attaching.LIMITS.attach()),
                                            folder.transfers()::lend,
                                            (request, response, handler, failure) -> null),
                                    CertifiedCalls.PASSED));
            access.setOrder(1);
            final FilterRegistrationBean<KeyedSaves> keys =
                    new FilterRegistrationBean<>(
                            new KeyedSaves(project -> HeldSaves.NONE, Duration.ofSeconds(1)));
            keys.setOrder(2);
            final WebServer server =
                    factory.getWebServer(
                            access,
                            keys,
                            new ServletRegistrationBean<>(new Digesting(), "/projects/*"));
            server.start();
            while (System.in.read() >= 0) {
                // Until the test closes the input.
            }
            // Destroyed, not only stopped, so its waiting thread ends and the process with it.
            server.destroy();
        }
    }

    /** Answers the size and the digest of the file a call brought. */
    private static final class Digesting extends HttpServlet {

        private static final long serialVersionUID = 1L;

        @Override
        protected void doPost(final HttpServletRequest request, final HttpServletResponse response)
                throws IOException {
            final Path file = AttachedFile.of(request).path();
            final MessageDigest digest = sha256();
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            final byte[] answer =
                    (Files.size(file) + " " + HexFormat.of().formatHex(digest.digest()))
                            .getBytes(StandardCharsets.UTF_8);
            response.setContentLength(answer.length);
            response.getOutputStream().write(answer);
        }
    }

    /** The digest the server and the test compare. */
    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
