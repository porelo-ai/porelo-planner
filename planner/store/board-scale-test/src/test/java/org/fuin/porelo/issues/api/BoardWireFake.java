package org.fuin.porelo.issues.api;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.BoardRef;
import org.fuin.porelo.issues.api.model.ChangeToken;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.Schema;
import org.fuin.porelo.issues.api.view.BoardContent;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.wire.varlink.Allowed;
import org.fuin.porelo.wire.varlink.VarlinkClient;
import org.fuin.porelo.wire.varlink.VarlinkServer;

/** An in-process tracker whose generated replies pass through both real wire codecs. */
public final class BoardWireFake implements AutoCloseable {

    /** Harmless access text required by the contract; no credential is read. */
    public static final String MARKER = "echo marker";

    private static final String HELD = "held";
    private static final String CHANGED = "changed";

    private final VarlinkServer server;
    private final Thread serving;
    private final InstalledIssueTracker wire;
    private final IssueTracker held;
    private volatile String since = "";
    private volatile int changes;

    /** Starts a local Unix socket tracker over an immutable board and one edited issue. */
    public BoardWireFake(
            final Path socket,
            final String board,
            final Schema schema,
            final List<Issue> issues,
            final Issue changed)
            throws IOException {
        final BoardContent content = new BoardContent(issues, new ChangeToken(HELD));
        this.held =
                new IssueTracker() {
                    @Override
                    @SuppressWarnings("unchecked")
                    public <R> R read(final View<R> view, final Progress progress) {
                        final Object answer;
                        if (view instanceof View.BoardSchema) {
                            answer = schema;
                        } else if (view instanceof View.WholeBoard) {
                            answer = content;
                        } else if (view instanceof View.Labels) {
                            answer = List.of();
                        } else {
                            throw new IllegalArgumentException("Unexpected held view: " + view);
                        }
                        return (R) answer;
                    }

                    @Override
                    public List<BatchResult> execute(
                            final List<Batch> batches, final Duration within) {
                        throw new IllegalStateException("The growth fixture writes nothing");
                    }
                };
        final Map<String, Object> defined = Map.of("schema", IssuesWire.schema(schema));
        final List<Map<String, Object>> pages = new ArrayList<>();
        for (int first = 0; first < issues.size(); first += 100) {
            final int end = Math.min(first + 100, issues.size());
            final Map<String, Object> page =
                    new LinkedHashMap<>(
                            Map.of(
                                    "issues",
                                    issues.subList(first, end).stream()
                                            .map(IssuesWire::issue)
                                            .toList(),
                                    "read",
                                    (long) end,
                                    "continues",
                                    end < issues.size()));
            if (end == issues.size()) {
                page.put("token", HELD);
            }
            pages.add(page);
        }
        final Map<String, Object> delta =
                Map.of(
                        "changed",
                        List.of(IssuesWire.issue(changed)),
                        "gone",
                        List.of(),
                        "whole",
                        false,
                        "failed",
                        Map.of(),
                        "read",
                        1L,
                        "continues",
                        false,
                        "token",
                        CHANGED);
        final Map<String, Object> unchanged =
                Map.of(
                        "changed",
                        List.of(),
                        "gone",
                        List.of(),
                        "whole",
                        false,
                        "failed",
                        Map.of(),
                        "read",
                        0L,
                        "continues",
                        false,
                        "token",
                        CHANGED);
        this.server = new VarlinkServer(socket, IssuesContract.ISSUES.varlinkInterface());
        server.method(
                "Schema", Allowed.OWNER, (caller, parameters, replies) -> replies.last(defined));
        server.method(
                "WholeBoard",
                Allowed.OWNER,
                (caller, parameters, replies) -> {
                    if (!board.equals(parameters.get("board"))) {
                        throw new IllegalArgumentException("Another board was requested");
                    }
                    for (int index = 0; index < pages.size(); index++) {
                        if (index + 1 == pages.size()) {
                            replies.last(pages.get(index));
                        } else {
                            replies.more(pages.get(index));
                        }
                    }
                });
        // The fixture's repositories hold no labels.
        server.method(
                "Labels",
                Allowed.OWNER,
                (caller, parameters, replies) -> replies.last(Map.of("labels", List.of())));
        server.method(
                "ChangedSince",
                Allowed.OWNER,
                (caller, parameters, replies) -> {
                    since = String.valueOf(parameters.get("since"));
                    changes++;
                    if (HELD.equals(since)) {
                        replies.last(delta);
                    } else if (CHANGED.equals(since)) {
                        replies.last(unchanged);
                    } else {
                        throw new IllegalArgumentException("An unknown change token was requested");
                    }
                });
        this.serving = Thread.ofPlatform().daemon().start(server);
        try {
            this.wire =
                    new InstalledIssueTracker(
                            new VarlinkClient(socket),
                            new Access(null, MARKER),
                            new BoardRef(board));
        } catch (final RuntimeException | Error failure) {
            server.close();
            throw failure;
        }
    }

    /** The actual client, including Varlink framing, UTF-8, JSON, and issue decoding. */
    public IssueTracker wire() {
        return wire;
    }

    /** Already decoded answers for the separate mapping measurement. */
    public IssueTracker held() {
        return held;
    }

    /** The token of the last change look, checked beside the resulting changed item. */
    public String since() {
        return since;
    }

    /** The number of change looks actually received. */
    public int changes() {
        return changes;
    }

    @Override
    public void close() throws InterruptedException {
        wire.close();
        server.close();
        if (!serving.join(Duration.ofSeconds(30))) {
            throw new IllegalStateException("The fake tracker did not stop");
        }
    }
}
