package org.fuin.porelo.planner.store.scale;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.fuin.porelo.build.github.issues.AdapterOnFake;
import org.fuin.porelo.forge.github.fake.Board;
import org.fuin.porelo.forge.github.fake.BoardGenerator;
import org.fuin.porelo.forge.github.fake.BoardShape;
import org.fuin.porelo.forge.github.fake.CostModel;
import org.fuin.porelo.forge.github.fake.Edits;
import org.fuin.porelo.forge.github.fake.FakeGitHub;
import org.fuin.porelo.forge.github.fake.FieldSpec;
import org.fuin.porelo.forge.github.fake.Served;
import org.fuin.porelo.issues.api.IssueTrackers;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.TokenHold;
import org.fuin.porelo.planner.store.TrackedProject;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.cache.BoardCopies;
import org.fuin.porelo.planner.store.cache.CopyFiles;
import org.fuin.porelo.planner.store.issues.FieldNames;
import org.fuin.porelo.planner.store.tracker.IssuesStoreOpener;
import org.fuin.porelo.planner.store.tracker.TrackerStore;
import org.slf4j.LoggerFactory;

/**
 * One case's world: a fake GitHub on a generated board of the operator's size, the GitHub adapter's
 * issue tracker on it and the tracker store over that tracker, each keeping its files under the
 * case's folder; and the figures of each step measured.
 */
final class ScaleRig implements AutoCloseable {

    /** The seed every case generates its board from, so every run reads the same board. */
    static final long SEED = 1;

    static final String ORG = "fake-org";

    static final URI FORGE = URI.create("https://github.com");

    static final String BOARD = FORGE + "/orgs/" + ORG + "/projects/1";

    static final BoardShape SHAPE = BoardShape.real();

    /** The share of each charged time the fake waits, so requests sent at once overlap. */
    static final double WAITING = 0.05;

    /** The project's states, the Status field's options in their order. */
    static final List<String> STATES =
            List.of("Idea", "Backlog", "Ready", "Implementing", "Review", "Finished", "Rejected");

    static final Workflow WORKFLOW =
            new Workflow(
                    STATES,
                    List.of(new Workflow.Phase("All", STATES)),
                    List.of("Finished", "Rejected"));

    /** The fields the store uses, as the planner's project on GitHub holds them. */
    static final List<FieldSpec> FIELDS =
            List.of(
                    FieldSpec.singleSelect(FieldNames.STATUS, STATES.toArray(String[]::new)),
                    FieldSpec.singleSelect(FieldNames.PRIORITY, "Urgent", "High", "Medium", "Low"),
                    FieldSpec.singleSelect(FieldNames.SIZE, "XS", "S", "M", "L", "XL"),
                    FieldSpec.singleSelect(FieldNames.RISK, "harm", "ordinary", "small"),
                    FieldSpec.singleSelect(FieldNames.WORKER, "Agent", "Manual"),
                    FieldSpec.number(FieldNames.RANK),
                    FieldSpec.number(FieldNames.ESTIMATE),
                    FieldSpec.number(FieldNames.MINUTES),
                    FieldSpec.number(FieldNames.VM_MINUTES),
                    FieldSpec.number(FieldNames.TOKENS),
                    FieldSpec.number(FieldNames.STAGES));

    /**
     * The most item pages a step asks without walking the board: a delta's own filtered pages. A
     * looser line would hide a partial walk.
     */
    static final int MOST_ITEM_PAGES = 3;

    /** The words the store logs a whole read with, before its cause. */
    static final String WHOLE = "Reading the board whole: ";

    /** The token the store lends each call; the fake checks none, so it is harmless text. */
    static final String TOKEN = "fake-token-of-the-scale-test";

    private static final CopyFiles OWN_FILES =
            new CopyFiles() {
                @Override
                public FileAttribute<?>[] ownerOnlyFile() {
                    return new FileAttribute<?>[0];
                }

                @Override
                public void requireOwnFile(final Path file, final boolean alone) {
                    if (Files.isSymbolicLink(file)) {
                        throw new IllegalStateException("a link: " + file);
                    }
                }
            };

    final String name;

    final FakeGitHub github;

    final Board board;

    private final Path files;

    private final Path records;

    private final ListAppender<ILoggingEvent> storeLog = new ListAppender<>();

    private final Logger storeLogger = (Logger) LoggerFactory.getLogger(TrackerStore.class);

    private final List<Step> steps = new ArrayList<>();

    private final List<String> unknown = new ArrayList<>();

    private PlanningStore store;

    /**
     * What one step asked of GitHub and what it cost.
     *
     * @param step the step's name
     * @param kinds the requests by kind, a 304 and a fault named beside its kind
     * @param requests every request
     * @param notModified the 304s
     * @param itemPages the requests that read the board's items page by page
     * @param chargedMillis GitHub's time for every request, added up
     * @param elapsedMillis GitHub's time on the longest chain, requests sent at once side by side
     * @param wallMillis the step's time on this machine, printed and never asserted
     * @param wholeReads the causes the store logged a whole read with during the step
     */
    record Step(
            String step,
            Map<String, Integer> kinds,
            int requests,
            int notModified,
            int itemPages,
            long chargedMillis,
            long elapsedMillis,
            long wallMillis,
            List<String> wholeReads) {

        /** Whether the step read the board whole, by the store's log or by GitHub's item pages. */
        boolean readWhole() {
            return !wholeReads.isEmpty() || itemPages > MOST_ITEM_PAGES;
        }

        @Override
        public String toString() {
            return step
                    + ": "
                    + requests
                    + " requests ("
                    + notModified
                    + " 304, "
                    + itemPages
                    + " item pages), GitHub "
                    + elapsedMillis
                    + " ms on the longest chain, "
                    + chargedMillis
                    + " ms added up, "
                    + wallMillis
                    + " ms here; whole reads "
                    + wholeReads
                    + "; "
                    + kinds;
        }
    }

    /**
     * Starts a fake on a newly generated board whose last change has settled, the adapter on it and
     * a store over the adapter.
     *
     * @param name the case's name, which its record is written under
     * @param files the case's folder
     */
    ScaleRig(final String name, final Path files) throws IOException {
        this.name = name;
        this.files = files;
        this.records = Path.of("target", "scale");
        Files.createDirectories(records);
        // Made as long ago as a change takes to settle, so the board's clock then stands with the
        // system's, which the GitHub client reads a rate limit's reset against.
        this.board =
                BoardGenerator.generate(
                        ORG,
                        1,
                        SHAPE,
                        SEED,
                        Clock.offset(Clock.systemUTC(), AdapterOnFake.SETTLED.negated()),
                        FIELDS);
        Edits.advance(board, AdapterOnFake.SETTLED);
        this.github = FakeGitHub.start(board, CostModel.measured().waiting(WAITING));
        storeLog.start();
        storeLogger.addAppender(storeLog);
        this.store = openStore();
    }

    /** The store as the planner holds it now. */
    PlanningStore store() {
        return store;
    }

    /**
     * Stands for a restart of the planner: a new store on the same copy, the adapter kept. The copy
     * is written beside the reads, so the restart waits until one lies on disk.
     */
    void restartPlanner() throws IOException, InterruptedException {
        final Path copies = files.resolve("planner");
        final long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!holdsFile(copies)) {
            if (System.nanoTime() > until) {
                throw new IllegalStateException("no board copy under " + copies + " after 30 s");
            }
            Thread.sleep(100);
        }
        store = openStore();
    }

    private static boolean holdsFile(final Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (var walk = Files.walk(directory)) {
            return walk.anyMatch(path -> Files.isRegularFile(path) && path.toFile().length() > 0);
        }
    }

    /**
     * Stands for a restart of the adapter's process alone. The store opens the adapter's tracker
     * anew on the same files for every call, so the adapter keeps nothing in memory between calls
     * and the next call already meets it as a restarted one.
     */
    void restartAdapter() {
        // Nothing is held to drop: see the method's comment.
    }

    /** Moves the board's clock on, as GitHub's time passes. */
    void settle() {
        Edits.advance(board, AdapterOnFake.SETTLED);
    }

    /**
     * Runs a step with GitHub's record and the store's log emptied before it, keeping its figures.
     *
     * @param step what the step is
     * @param work the step
     * @return its answer
     */
    <T> T measure(final String step, final Supplier<T> work) {
        github.clearServed();
        storeLog.list.clear();
        final long started = System.nanoTime();
        try {
            return work.get();
        } finally {
            final long wall = (System.nanoTime() - started) / 1_000_000;
            final Step figures = figures(step, github.served(), github.elapsed(), wall);
            steps.add(figures);
            System.out.println(name + " | " + figures);
        }
    }

    /** Runs a step without measuring it, GitHub's record emptied after it. */
    <T> T prepare(final Supplier<T> work) {
        try {
            return work.get();
        } finally {
            noteUnknown(github.served());
            github.clearServed();
        }
    }

    /** The steps measured so far. */
    List<Step> steps() {
        return List.copyOf(steps);
    }

    /** The requests the fake did not know, which make every figure of the case unsure. */
    List<String> unknown() {
        return List.copyOf(unknown);
    }

    /**
     * The board as GitHub holds it now, read whole by a new adapter and a new store on folders of
     * their own, so neither the store's own saves nor its copy can stand in for what GitHub holds.
     */
    org.fuin.porelo.planner.store.Board fromGitHub() {
        final Path fresh = files.resolve("fresh-" + System.nanoTime());
        final IssueTrackers trackers = AdapterOnFake.trackers(github, fresh.resolve("adapter"));
        return prepare(() -> open(trackers, fresh.resolve("planner")).board());
    }

    /** The planner's names of the board's first issues, as many as asked, drafts left out. */
    List<String> issues(final int count) {
        return IntStream.range(0, store.board().issues().size())
                .mapToObj(index -> store.board().issues().get(index).id())
                .limit(count)
                .toList();
    }

    @Override
    public void close() throws IOException {
        storeLogger.detachAppender(storeLog);
        github.close();
        writeRecord();
    }

    private PlanningStore openStore() {
        return open(
                AdapterOnFake.trackers(github, files.resolve("adapter")), files.resolve("planner"));
    }

    private PlanningStore open(final IssueTrackers trackers, final Path copies) {
        try {
            // The planner's cache folder stands before a store opens, as the app makes it.
            Files.createDirectories(copies);
        } catch (final IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        final TrackedProject project = project();
        final IssuesStoreOpener opener =
                new IssuesStoreOpener(
                                new TokenHold(origin -> TOKEN, Duration.ofSeconds(30)),
                                trackers,
                                instance -> github.base(),
                                Duration.ofSeconds(30))
                        .keepingCopies(() -> new BoardCopies(copies, OWN_FILES));
        return opener.open(project, () -> project);
    }

    private TrackedProject project() {
        final List<String> repositories =
                IntStream.rangeClosed(1, SHAPE.repositories())
                        .mapToObj(index -> String.format("repo-%02d", index))
                        .toList();
        return new TrackedProject(
                FORGE,
                ORG,
                IssuesStoreOpener.KIND,
                "1",
                ProjectRepository.named(repositories),
                WORKFLOW,
                new Work(Map.of(), List.of()),
                "c0ffee0",
                states -> states.isEmpty() ? null : states.get(0),
                "github",
                BOARD);
    }

    private Step figures(
            final String step, final List<Served> served, final Duration elapsed, final long wall) {
        final Map<String, Integer> kinds = new TreeMap<>();
        int notModified = 0;
        long charged = 0;
        int itemPages = 0;
        for (final Served one : served) {
            final String key =
                    one.kind()
                            + (one.notModified() ? " 304" : "")
                            + ("none".equals(one.fault()) ? "" : " fault " + one.fault());
            kinds.merge(key, 1, Integer::sum);
            if (one.notModified()) {
                notModified++;
            }
            charged += one.charged().toMillis();
            if (itemPage(one)) {
                itemPages++;
            }
        }
        noteUnknown(served);
        final List<String> whole = new ArrayList<>();
        for (final ILoggingEvent event : List.copyOf(storeLog.list)) {
            final String line = event.getFormattedMessage();
            if (line.startsWith(WHOLE)) {
                whole.add(line.substring(WHOLE.length()));
            }
        }
        return new Step(
                step,
                kinds,
                served.size(),
                notModified,
                itemPages,
                charged,
                elapsed.toMillis(),
                wall,
                whole);
    }

    private void noteUnknown(final List<Served> served) {
        for (final Served one : served) {
            if ("unknown".equals(one.kind()) || one.status() == 501) {
                unknown.add(one.method() + " " + one.path() + " (" + one.kind() + ")");
            }
        }
    }

    private static boolean itemPage(final Served one) {
        return one.kind().equals("GraphQL ProjectItems")
                || one.kind().equals("GraphQL ProjectItemStamps")
                || (one.kind().equals("GET /orgs/{org}/projectsV2/{number}/items")
                        && one.status() == 200);
    }

    private void writeRecord() throws IOException {
        final StringBuilder json =
                new StringBuilder("{\"case\":\"").append(name).append("\",\"steps\":[");
        for (int index = 0; index < steps.size(); index++) {
            final Step step = steps.get(index);
            json.append(index == 0 ? "" : ",")
                    .append("{\"step\":\"")
                    .append(step.step().replace("\"", "'"))
                    .append("\",\"requests\":")
                    .append(step.requests())
                    .append(",\"notModified\":")
                    .append(step.notModified())
                    .append(",\"itemPages\":")
                    .append(step.itemPages())
                    .append(",\"elapsedMillis\":")
                    .append(step.elapsedMillis())
                    .append(",\"chargedMillis\":")
                    .append(step.chargedMillis())
                    .append(",\"wallMillis\":")
                    .append(step.wallMillis())
                    .append(",\"wholeReads\":")
                    .append(step.wholeReads().size())
                    .append('}');
        }
        json.append("],\"unknown\":").append(unknown.size()).append("}\n");
        Files.writeString(records.resolve(name + ".json"), json, StandardCharsets.UTF_8);
    }
}
