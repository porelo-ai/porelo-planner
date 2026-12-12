package org.fuin.porelo.planner.store.scale;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fuin.porelo.issues.api.Access;
import org.fuin.porelo.issues.api.InstalledIssueTrackers;
import org.fuin.porelo.issues.api.IssueTrackers;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.model.BoardRef;
import org.fuin.porelo.issues.api.model.Schema;
import org.fuin.porelo.issues.api.model.ScopeRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.tracker.IssuesStoreOpener;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.adapter.AdapterDirectory;

/**
 * A planner start through an installed adapter, made the way the planner makes it: the adapter is
 * found in an adapter catalog and started as {@link InstalledIssueTrackers}, and the tracker store
 * reads the whole board through its {@code WholeBoard} view. No board copy is read or written.
 *
 * <p>The catalog holds one adapter, {@value #NAME}, whose executable runs the given launcher with
 * {@code XDG_CACHE_HOME} set to the given cache directory, so the adapter answers from that cache.
 * The planner hands the adapter the cache's stand-in access text, no token, so the adapter answers
 * the whole board and its schema from the cache alone and asks GitHub nothing.
 */
final class AdapterStart {

    /** The state a closed issue of the board stands in. */
    private static final String CLOSED = "Closed";

    /** The stand-in access text the fixed cache is filed under; no secret. */
    static final String STAND_IN = "porelo-fixture-not-a-token";

    /** The adapter's name in the catalog. */
    static final String NAME = "github";

    private static final Pattern BOARD =
            Pattern.compile("https://([^/]+)/orgs/([^/]+)/projects/([0-9]+)");

    private final AdapterDirectory catalog;
    private final Path socket;
    private final TrackedProject project;

    private AdapterStart(
            final AdapterDirectory catalog, final Path socket, final TrackedProject project) {
        this.catalog = catalog;
        this.socket = socket;
        this.project = project;
    }

    /**
     * Lays out the catalog and reads the board's schema once, outside any measurement, for the
     * project's states and repositories.
     *
     * @param launcher the adapter's executable launcher
     * @param cache the cache directory the adapter is given as {@code XDG_CACHE_HOME}
     * @param board the board's https address, {@code https://<host>/orgs/<owner>/projects/<n>}
     * @param files a private directory of the test's own
     * @return the start
     * @throws IOException when the catalog cannot be written
     */
    static AdapterStart prepared(
            final Path launcher, final Path cache, final String board, final Path files)
            throws IOException {
        final Matcher parts = BOARD.matcher(board);
        if (!parts.matches()) {
            throw new IllegalArgumentException(
                    "The board is no https://<host>/orgs/<owner>/projects/<number>: " + board);
        }
        final Path root = directory(files.resolve("catalog"));
        final Path adapter = directory(root.resolve(NAME));
        final Path executable = adapter.resolve(AdapterDirectory.EXECUTABLE);
        // The adapter takes only a cache of its user's own that no one else can read, and rewrites
        // it after a call that changed its data: so it gets a private copy of its own.
        final Path own = owned(cache, directory(files.resolve("cache")));
        Files.writeString(
                executable,
                "#!/bin/sh\nXDG_CACHE_HOME="
                        + quoted(own.toAbsolutePath())
                        + " exec "
                        + quoted(launcher.toAbsolutePath())
                        + " \"$@\"\n",
                StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        final AdapterDirectory catalog = new AdapterDirectory(List.of(root));
        final Path socket = directory(files.resolve("sockets")).resolve(NAME + ".sock");
        final Schema schema;
        try (InstalledIssueTrackers trackers =
                new InstalledIssueTrackers(NAME, catalog, socket, LimitFactors.DEFAULT)) {
            schema =
                    trackers.open(new Access(null, STAND_IN), new BoardRef(board))
                            .read(new View.BoardSchema(), Progress.NONE);
        }
        // Every column in one phase, and one closed state the board's closed issues stand in, so
        // each story is placed and paged.
        final List<String> placed =
                java.util.stream.Stream.concat(
                                schema.columns().stream(), java.util.stream.Stream.of(CLOSED))
                        .distinct()
                        .toList();
        final Workflow workflow =
                new Workflow(placed, List.of(new Workflow.Phase("All", placed)), List.of(CLOSED));
        final List<String> repositories =
                schema.scopes().stream().map(ScopeRef::value).map(AdapterStart::last).toList();
        final TrackedProject project =
                new TrackedProject(
                        URI.create("https://" + parts.group(1)),
                        parts.group(2),
                        IssuesStoreOpener.KIND,
                        parts.group(3),
                        ProjectRepository.named(repositories),
                        workflow,
                        new Work(Map.of(), List.of()),
                        "c0ffee0",
                        states -> states.isEmpty() ? null : states.getFirst(),
                        NAME,
                        board);
        return new AdapterStart(catalog, socket, project);
    }

    /**
     * Starts the adapter, as the planner does at its first read of the board.
     *
     * @return the adapter's issue trackers; closing them ends the adapter
     */
    InstalledIssueTrackers started() {
        return new InstalledIssueTrackers(NAME, catalog, socket, LimitFactors.DEFAULT);
    }

    /**
     * The tracker store over the started adapter, without a board copy.
     *
     * @param trackers the adapter's issue trackers
     * @return the store, which reads the board at its first question
     */
    PlanningStore store(final IssueTrackers trackers) {
        return new IssuesStoreOpener(
                        new TokenHold(origin -> STAND_IN, Duration.ofSeconds(30)),
                        trackers,
                        instance -> null,
                        Duration.ofSeconds(30))
                .refreshing(Runnable::run)
                // A start is measured to its first page, which waits for no label read; the read
                // that answer begins is not run, so no thread of it asks the adapter beside the
                // next start or after the adapter ended.
                .labelling(read -> {})
                .open(project, () -> project);
    }

    /** Copies a cache directory into a private one: folders 0700, files 0600. */
    private static Path owned(final Path from, final Path into) throws IOException {
        try (var walk = Files.walk(from)) {
            for (final Path each : walk.toList()) {
                final Path to = into.resolve(from.relativize(each).toString());
                if (Files.isDirectory(each)) {
                    directory(to);
                } else {
                    Files.copy(each, to);
                    Files.setPosixFilePermissions(to, PosixFilePermissions.fromString("rw-------"));
                }
            }
        }
        return into;
    }

    private static Path directory(final Path path) throws IOException {
        Files.createDirectories(path);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        return path;
    }

    private static String quoted(final Path path) {
        final String text = path.toString();
        if (text.indexOf('\'') >= 0) {
            throw new IllegalArgumentException("A path with a single quote: " + text);
        }
        return "'" + text + "'";
    }

    private static String last(final String scope) {
        final String trimmed = scope.endsWith("/") ? scope.substring(0, scope.length() - 1) : scope;
        return trimmed.substring(trimmed.lastIndexOf('/') + 1);
    }
}
