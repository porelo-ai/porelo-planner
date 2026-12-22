package org.fuin.porelo.issues.api;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.contracts.adapter.issues.ChangedSinceAnswer;
import org.fuin.porelo.contracts.adapter.issues.LabelsAnswer;
import org.fuin.porelo.contracts.adapter.issues.Operation;
import org.fuin.porelo.contracts.adapter.issues.SchemaAnswer;
import org.fuin.porelo.contracts.adapter.issues.WholeBoardAnswer;
import org.fuin.porelo.contracts.http.HttpClient;
import org.fuin.porelo.contracts.http.standin.HttpStandIn;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.model.BoardRef;
import org.fuin.porelo.issues.api.model.ChangeToken;
import org.fuin.porelo.issues.api.model.Issue;
import org.fuin.porelo.issues.api.model.Schema;
import org.fuin.porelo.issues.api.view.BoardContent;
import org.fuin.porelo.issues.api.view.View;

/** An in-process tracker whose generated replies pass through both real wire codecs. */
public final class BoardWireFake implements AutoCloseable {

    /** Harmless access text required by the contract; no credential is read. */
    public static final String MARKER = "echo marker";

    private static final String HELD = "held";
    private static final String CHANGED = "changed";

    private final HttpStandIn server;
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
        // Built once, so that no answer adds the making of its document to what is measured.
        final Map<String, Object> defined =
                new SchemaAnswer(IssuesWire.schema(schema)).toDocument();
        final List<Map<String, Object>> pages = new ArrayList<>();
        for (int first = 0; first < issues.size(); first += 100) {
            final int end = Math.min(first + 100, issues.size());
            pages.add(
                    new WholeBoardAnswer(
                                    IssuesWire.each(issues.subList(first, end), IssuesWire::issue),
                                    end,
                                    end < issues.size(),
                                    end == issues.size() ? HELD : null)
                            .toDocument());
        }
        final Map<String, Object> delta =
                new ChangedSinceAnswer(
                                List.of(IssuesWire.issue(changed)),
                                List.of(),
                                false,
                                Map.of(),
                                1L,
                                false,
                                CHANGED)
                        .toDocument();
        final Map<String, Object> unchanged =
                new ChangedSinceAnswer(List.of(), List.of(), false, Map.of(), 0L, false, CHANGED)
                        .toDocument();
        final Map<String, Object> labels = new LabelsAnswer(List.of()).toDocument();
        this.server = HttpStandIn.at(socket);
        server.on(Operation.SCHEMA, (asked, answering) -> answering.document(defined));
        server.on(
                Operation.WHOLE_BOARD,
                (asked, answering) -> {
                    if (!board.equals(asked.document().get("board"))) {
                        throw new IllegalArgumentException("Another board was requested");
                    }
                    for (int index = 0; index < pages.size(); index++) {
                        if (index + 1 == pages.size()) {
                            answering.last(pages.get(index));
                        } else {
                            answering.more(pages.get(index));
                        }
                    }
                });
        // The fixture's repositories hold no labels.
        server.on(Operation.LABELS, (asked, answering) -> answering.document(labels));
        server.on(
                Operation.CHANGED_SINCE,
                (asked, answering) -> {
                    since = String.valueOf(asked.document().get("since"));
                    changes++;
                    if (HELD.equals(since)) {
                        answering.last(delta);
                    } else if (CHANGED.equals(since)) {
                        answering.last(unchanged);
                    } else {
                        throw new IllegalArgumentException("An unknown change token was requested");
                    }
                });
        try {
            this.wire =
                    new InstalledIssueTracker(
                            HttpClient.of(
                                    new HttpClient.Settings(
                                            socket, Duration.ofSeconds(10), peer -> {})),
                            new Access(null, MARKER),
                            new BoardRef(board));
        } catch (final RuntimeException | Error failure) {
            server.close();
            throw failure;
        }
    }

    /** The actual client, including HTTP framing, UTF-8, JSON, and issue decoding. */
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
    public void close() {
        wire.close();
        server.close();
    }
}
