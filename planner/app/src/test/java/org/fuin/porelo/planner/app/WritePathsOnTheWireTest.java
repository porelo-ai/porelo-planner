package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.fuin.porelo.forge.github.GitHubClient;
import org.fuin.porelo.planner.store.TopicLabels;
import org.fuin.porelo.planner.store.tracker.RepositoryLabels;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/**
 * Guards that the counts the stand-in notes are those the planner's own client counts: one driven
 * path sent through it to an HTTP client that answers as GitHub does.
 */
class WritePathsOnTheWireTest {

    @TempDir Path state;

    private static String label(final String name) {
        final TopicLabels.Label topic =
                TopicLabels.ALL.stream()
                        .filter(each -> each.name().equals(name))
                        .findFirst()
                        .orElseThrow();
        return WritePathRig.JSON
                .createObjectNode()
                .put("id", 1)
                .put("node_id", "LA_1")
                .put("url", "https://api.github.com/labels")
                .put("name", name)
                .put("color", topic.color())
                .put("default", false)
                .put("description", topic.description())
                .toString();
    }

    @Test
    void aPathCountsTheSameThroughTheHttpClientAsThroughTheStandIn() throws Exception {
        // Harm: a table of counts that has nothing to do with the requests that leave the planner,
        // or a log line that leaves some of them out.
        final WritePaths.Entry entry =
                WritePaths.ALL.stream()
                        .filter(each -> each.name().startsWith("saveCorrection, labels"))
                        .findFirst()
                        .orElseThrow();
        final WritePathRig.Counts noted;
        final List<String> standIn = new ArrayList<>();
        try (WritePathRig rig = new WritePathRig(state.resolve("stand-in"))) {
            final WritePathRig.Call call = Objects.requireNonNull(entry.drive()).prepare(rig, 1);
            final ListAppender<ILoggingEvent> lines = logged();
            noted = rig.measure(call);
            lines.list.forEach(line -> standIn.add(numbers(line.getFormattedMessage())));
        }
        final Labels http = new Labels();
        final GitHubClient client =
                new GitHubClient(URI.create("https://api.github.com"), new TimedHttpClient(http));
        final List<String> wire = new ArrayList<>();
        try (WritePathRig rig =
                new WritePathRig(
                        state.resolve("wire"),
                        forge ->
                                new StoreConfiguration.Forge(
                                        forge.queries(),
                                        forge.writes(),
                                        forge.conditional(),
                                        forge.issues(),
                                        forge.items(),
                                        RepositoryLabels.Forge.over(client)))) {
            final WritePathRig.Call call = Objects.requireNonNull(entry.drive()).prepare(rig, 1);
            http.asked.clear();
            final ListAppender<ILoggingEvent> lines = logged();
            call.run();
            lines.list.forEach(line -> wire.add(numbers(line.getFormattedMessage())));
        }

        assertThat(wire).as("the lines' counts").isNotEmpty().isEqualTo(standIn);
        assertThat(http.asked)
                .as("what left the planner, as the stand-in noted it: %s", noted)
                .containsExactly("GET", "POST");
        assertThat(noted.before()).as("the reads noted").isEqualTo(Map.of("labels", 1));
        assertThat(noted.writes()).as("the writes noted").isEqualTo(Map.of("createLabel", 1));
    }

    @AfterEach
    void leaveTheLog() {
        ((Logger) LoggerFactory.getLogger(CallLog.class)).detachAndStopAllAppenders();
    }

    private static ListAppender<ILoggingEvent> logged() {
        final Logger logger = (Logger) LoggerFactory.getLogger(CallLog.class);
        logger.detachAndStopAllAppenders();
        final ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        return lines;
    }

    /** A line's counts without its times, the client's being the machine's. */
    private static String numbers(final String line) {
        return line.replaceAll("\\d+ us", "us");
    }

    /** GitHub's labels of a repository, one topic label missing. */
    private static final class Labels extends HttpClient {

        private final List<String> asked = new ArrayList<>();

        @Override
        public <T> HttpResponse<T> send(
                final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
            asked.add(request.method());
            final boolean read = request.method().equals("GET");
            final String body =
                    read
                            ? TopicLabels.NAMES.stream()
                                    .skip(1)
                                    .map(WritePathsOnTheWireTest::label)
                                    .collect(Collectors.joining(",", "[", "]"))
                            : label(TopicLabels.NAMES.getFirst());
            return new Reply<>(request, read ? 200 : 201, handler, body);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                final HttpRequest request, final HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                final HttpRequest request,
                final HttpResponse.BodyHandler<T> handler,
                final HttpResponse.PushPromiseHandler<T> push) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLParameters sslParameters() {
            return new SSLParameters();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }

    /** An answer of GitHub. */
    private static final class Reply<T> implements HttpResponse<T>, HttpResponse.ResponseInfo {

        private final HttpRequest request;
        private final int status;
        private final T body;

        private Reply(
                final HttpRequest request,
                final int status,
                final HttpResponse.BodyHandler<T> handler,
                final String text) {
            this.request = request;
            this.status = status;
            final HttpResponse.BodySubscriber<T> subscriber = handler.apply(this);
            subscriber.onSubscribe(
                    new Flow.Subscription() {
                        @Override
                        public void request(final long count) {}

                        @Override
                        public void cancel() {}
                    });
            subscriber.onNext(List.of(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8))));
            subscriber.onComplete();
            this.body = subscriber.getBody().toCompletableFuture().join();
        }

        @Override
        public int statusCode() {
            return status;
        }

        @Override
        public HttpRequest request() {
            return request;
        }

        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(
                    Map.of("Content-Type", List.of("application/json")), (name, value) -> true);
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
            return request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
