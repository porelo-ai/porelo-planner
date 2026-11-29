package org.fuin.porelo.planner.store.git;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Correction;
import org.fuin.porelo.planner.store.Dependencies;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.NewIssue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TextFormat;
import org.fuin.porelo.planner.store.Tracker;
import org.fuin.porelo.planner.store.Version;
import org.fuin.porelo.planner.store.Warning;
import org.fuin.porelo.planner.store.Work;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.files.ProjectLock;
import org.fuin.porelo.planner.store.git.stories.StageRecords;
import org.fuin.porelo.planner.store.git.stories.StoryHead;
import org.fuin.porelo.wire.LimitFactors;
import org.jspecify.annotations.Nullable;

/**
 * A project's {@link PlanningStore} in Git. Every answer comes from one board in memory; a check
 * asks each remote only for its branch's commit, and fetches and reads again only the repositories
 * that moved.
 */
public final class GitStore implements PlanningStore {

    /** One board and what it was made of. */
    private record Snapshot(
            Board board, Map<String, String> commits, Map<String, Part> parts, Instant checked) {}

    /**
     * How long a save waits for a check or another save of the project, before the factor {@code
     * machines}.
     */
    private static final Duration LOCK_WAIT = Duration.ofSeconds(30);

    /** A story's or an issue's file, its id the first group. */
    private static final java.util.regex.Pattern ADDED =
            java.util.regex.Pattern.compile(
                    "stories/(ST[0-9]+)(?:-[^/]*)?\\.md|issues/(?:[^/]+/)?([A-Z]{1,3}[0-9]{2,3})-[^/]*\\.md");

    /** The writes of a save that only adds. */
    private static final Writes NO_WRITES = new Writes(Map.of(), Map.of());

    private final List<Repository> repositories;

    private final Remote remote;

    private final PartReader reader;

    private final ProjectLock lock;

    private final Clock clock;

    private final Duration interval;

    private final int parallel;

    private final Executor background;

    private final LocalSaves saves;

    private final AtomicReference<@Nullable Snapshot> current = new AtomicReference<>();

    private final AtomicBoolean checking = new AtomicBoolean();

    private final AtomicBoolean retired = new AtomicBoolean();

    private final AtomicReference<@Nullable StoreException> lastFailure = new AtomicReference<>();

    private final List<Consumer<Board>> listeners = new CopyOnWriteArrayList<>();

    /** Makes the swap of the board and the line up of its telling one step. */
    private final Object swapping = new Object();

    /** The boards swapped in and not yet told, in the order they were swapped in. */
    private final Queue<Board> untold = new ConcurrentLinkedQueue<>();

    /** Whether a thread is telling the listeners, which then tells every board lined up after. */
    private final AtomicBoolean telling = new AtomicBoolean();

    /** How long a save waits for a check or another save of the project. */
    private final Duration lockWait;

    /** How often a result is saved again on a board a check swapped in meanwhile. */
    private final int resultAttempts;

    /**
     * Makes a store.
     *
     * @param repositories the project's repositories, its own first
     * @param remote reaches them
     * @param reader reads one at a commit
     * @param lock keeps a refresh and a save of the project apart
     * @param clock tells when the last check was
     * @param interval how old the last check may be before a request starts another
     * @param parallel how many remotes are asked at once
     * @param background runs a check a request started
     */
    public GitStore(
            final List<Repository> repositories,
            final Remote remote,
            final PartReader reader,
            final ProjectLock lock,
            final Clock clock,
            final Duration interval,
            final int parallel,
            final Executor background) {
        this(
                repositories,
                remote,
                reader,
                lock,
                clock,
                interval,
                parallel,
                background,
                LocalSaves.none(repositories, remote));
    }

    /**
     * Makes a store whose saves stand in the planner's own clones and are pushed in the background.
     *
     * @param repositories the project's repositories, its own first
     * @param remote reaches them
     * @param reader reads one at a commit
     * @param lock keeps a refresh and a save of the project apart
     * @param clock tells when the last check was
     * @param interval how old the last check may be before a request starts another
     * @param parallel how many remotes are asked at once
     * @param background runs a check a request started
     * @param saves holds the saves and pushes them
     */
    public GitStore(
            final List<Repository> repositories,
            final Remote remote,
            final PartReader reader,
            final ProjectLock lock,
            final Clock clock,
            final Duration interval,
            final int parallel,
            final Executor background,
            final LocalSaves saves) {
        this(
                repositories,
                remote,
                reader,
                lock,
                clock,
                interval,
                parallel,
                background,
                saves,
                LimitFactors.DEFAULT);
    }

    /**
     * Makes a store whose saves stand in the planner's own clones and are pushed in the background,
     * its wait for the project's lock and its saves again of a result following the factors.
     *
     * @param repositories the project's repositories, its own first
     * @param remote reaches them
     * @param reader reads one at a commit
     * @param lock keeps a refresh and a save of the project apart
     * @param clock tells when the last check was
     * @param interval how old the last check may be before a request starts another
     * @param parallel how many remotes are asked at once
     * @param background runs a check a request started
     * @param saves holds the saves and pushes them
     * @param limits the factors: {@code machines} for the lock's wait, {@code retries} for a
     *     result's saves again
     */
    public GitStore(
            final List<Repository> repositories,
            final Remote remote,
            final PartReader reader,
            final ProjectLock lock,
            final Clock clock,
            final Duration interval,
            final int parallel,
            final Executor background,
            final LocalSaves saves,
            final LimitFactors limits) {
        if (repositories.isEmpty()) {
            throw new IllegalArgumentException("A project has at least its own repository");
        }
        if (repositories.stream().map(Repository::name).distinct().count() != repositories.size()) {
            throw new IllegalArgumentException("A project names a repository twice");
        }
        this.repositories = List.copyOf(repositories);
        this.remote = remote;
        this.reader = reader;
        this.lock = lock;
        this.clock = clock;
        this.interval = interval;
        this.parallel = parallel;
        this.background = background;
        this.saves = saves;
        this.lockWait = limits.machines(LOCK_WAIT);
        this.resultAttempts = limits.tries(RESULT_ATTEMPTS);
        saves.tell(this::pushed);
    }

    /**
     * Answers the board in memory at once; when the last check is older than the interval, one
     * check starts in the background, and requests meanwhile share it.
     */
    /** The Git store keeps the stories and issues as Markdown files in the project's repository. */
    @Override
    public Tracker tracker() {
        return Tracker.GIT;
    }

    @Override
    public Board board() {
        Snapshot snapshot = current.get();
        if (snapshot == null) {
            snapshot = fromClones().orElse(null);
            if (snapshot == null) {
                return refresh();
            }
            // A save a former start left unpushed goes out now.
            saves.push();
        }
        if (!clock.instant().isBefore(snapshot.checked().plus(interval))
                && checking.compareAndSet(false, true)) {
            background.execute(
                    () -> {
                        try {
                            refresh();
                            lastFailure.set(null);
                        } catch (final StoreException e) {
                            // The board stays as it was; the failure is told, not thrown at a
                            // reader.
                            lastFailure.set(e);
                        } catch (final RuntimeException e) {
                            lastFailure.set(
                                    new StoreException.Unreadable(
                                            repositories.get(0).name(),
                                            GitRunner.scrubbed(causes(e))));
                        } finally {
                            checking.set(false);
                        }
                    });
        }
        return snapshot.board();
    }

    /**
     * When the board held was last checked against the remotes, while it is the board given; empty
     * for a board read from the clones alone, before any check.
     */
    @Override
    public java.util.Optional<Instant> boardReadAt(final Board board) {
        final Snapshot snapshot = current.get();
        return snapshot == null
                        || snapshot.checked().equals(Instant.MIN)
                        || !snapshot.board().revision().equals(board.revision())
                ? java.util.Optional.empty()
                : java.util.Optional.of(snapshot.checked());
    }

    @Override
    public Board refresh() {
        final Board board = refreshed();
        // A push that failed is tried again with each check.
        saves.push();
        return board;
    }

    private Board refreshed() {
        return refreshed(lock.acquire());
    }

    /** Refreshes under a lock already held, which this releases. */
    private Board refreshed(final ProjectLock.Held lease) {
        try (ProjectLock.Held held = lease) {
            return atTips().board();
        }
    }

    /**
     * Reads every repository at its tip now and swaps the board in: a repository with saves not
     * pushed yet at its last save, every other at its remote's branch. The caller holds the
     * project's lock.
     */
    private Snapshot atTips() {
        requireActive();
        final Snapshot old = current.get();
        final java.util.concurrent.atomic.AtomicBoolean rulesMoved =
                new java.util.concurrent.atomic.AtomicBoolean();
        final Map<String, String> commits =
                each(
                        repository -> {
                            final boolean pending = saves.pending(repository.name());
                            final String tip = tip(repository, old, pending);
                            // In the same task as the own branch's fetch, never beside it; while
                            // saves wait, no remote is asked and the default last fetched stands.
                            if (own(repository) && repository.branch() != null && !pending) {
                                rulesMoved.set(defaultMoved(repository));
                            }
                            return tip;
                        });
        return readAt(old, commits, clock.instant(), rulesMoved.get());
    }

    /**
     * A repository's tip now: with saves not pushed yet, its last save, never fetched over;
     * otherwise its branch's.
     */
    private String tip(
            final Repository repository, final @Nullable Snapshot old, final boolean pending) {
        final String name = repository.name();
        if (pending) {
            return saves.tip(name).orElseThrow();
        }
        final String head = remote.head(name, repository.url(), repository.branch());
        if (old != null && head.equals(old.commits().get(name))) {
            return head;
        }
        return remote.fetch(name, repository.url(), repository.branch());
    }

    /**
     * Fetches the own repository's default branch, whose work rules alone count, when it moved
     * since it was last fetched, and answers whether it did.
     */
    private boolean defaultMoved(final Repository own) {
        final String name = own.name();
        final Optional<String> fetched = remote.fetchedDefault(name);
        if (fetched.isPresent() && fetched.get().equals(remote.head(name, own.url(), null))) {
            return false;
        }
        remote.fetchDefault(name, own.url());
        return true;
    }

    /**
     * Reads the board at every repository's tip the store holds, asking no remote: its last save
     * not pushed yet, or the commit last fetched, as a save on the revision reads it. A repository
     * whose tip moved since the board was read, as a round of pushes moves it, is read anew. The
     * caller holds the project's lock.
     */
    private Snapshot atClones() {
        requireActive();
        final Snapshot old = current.get();
        if (old == null) {
            // No board was read yet, so there is no tip the store holds.
            return atTips();
        }
        final Map<String, String> commits = new LinkedHashMap<>();
        for (final Repository repository : repositories) {
            final String name = repository.name();
            commits.put(name, saves.tip(name).orElseGet(() -> of(old.commits(), name)));
        }
        return commits.equals(old.commits()) ? old : readAt(old, commits, old.checked());
    }

    /** Reads the board at the commits, each repository whose commit did not move kept as read. */
    private Snapshot readAt(
            final @Nullable Snapshot old,
            final Map<String, String> commits,
            final Instant checked) {
        return readAt(old, commits, checked, false);
    }

    /**
     * Reads the board at the commits, each repository whose commit did not move kept as read, the
     * own one read anew also when its default branch, which its work rules come from, moved.
     */
    private Snapshot readAt(
            final @Nullable Snapshot old,
            final Map<String, String> commits,
            final Instant checked,
            final boolean rulesMoved) {
        final String own = repositories.get(0).name();
        final Part ownPart =
                old != null && !rulesMoved && unchanged(old, commits, own)
                        ? of(old.parts(), own)
                        : ownPart(of(commits, own));
        final org.fuin.porelo.planner.store.git.stories.Workflow project = project(ownPart);
        // A part read against another workflow is read again, since its checks may differ.
        final boolean sameWorkflow =
                old != null && sameWorkflow(of(old.parts(), own).workflow(), project);
        final Map<String, Part> parts =
                each(
                        repository -> {
                            final String name = repository.name();
                            if (own(repository)) {
                                return ownPart;
                            }
                            if (old != null && sameWorkflow && unchanged(old, commits, name)) {
                                return of(old.parts(), name);
                            }
                            return reader.read(repository, of(commits, name), project);
                        });
        return swap(commits, parts, checked);
    }

    /**
     * Saves the writes: every repository they change gets one commit in the planner's own clone,
     * all built and read back before any stands, and the answer comes once they stand; the pushes
     * follow in the background, the others' before the own.
     */
    @Override
    public Board save(final Revision revision, final Writes writes) {
        refuseReasons(writes);
        return saved(revision, writes, List.of(), null, null).board();
    }

    /** An issue file has no place for the person's sentence, so it is never dropped unsaid. */
    private static void refuseReasons(final Writes writes) {
        if (writes.reasons()) {
            final String item =
                    writes.issueReasons().keySet().stream()
                            .findFirst()
                            .orElseGet(() -> writes.storyReasons().keySet().iterator().next());
            throw new StoreException.NotSavable(item, "the Git store keeps no reason");
        }
    }

    /**
     * Saves the writes when none of the items they change changed since the caller saw them. Under
     * the project's lock the board is read at the tips the store holds, asking no remote, as a save
     * on the revision is; each target's version there is compared with the one seen, and the whole
     * save is built on those tips: its heads, stage records, indexes and the stories' files the
     * index writes come from that base, so a change to other files a check fetched since the
     * caller's read stands beneath the save. When a repository moved again before the save's
     * commits could stand, the save is read and built anew, a few times at most.
     *
     * @param basis the versions the caller saw, by id; it names every item the writes change
     * @param writes the writes
     * @return the board after the save
     * @throws StoreException.BasisIncomplete when the basis lacks an item the writes change
     * @throws StoreException.Changed when an item the writes change changed since it was seen
     * @throws StoreException.Busy when the repositories kept moving under every attempt
     */
    public Board save(final Basis basis, final Writes writes) {
        return save(basis, writes, Recheck.none());
    }

    /**
     * Saves the writes as {@link #save(Basis, Writes)} does, running the recheck's rule on each
     * board read at the tips, after the targets' versions are checked and before anything is built;
     * the Git store holds every item of the project, so the rule reads that board.
     */
    @Override
    public Board save(final Basis basis, final Writes writes, final Recheck recheck) {
        refuseReasons(writes);
        final String own = repositories.get(0).name();
        final Saved saved;
        try (ProjectLock.Held held =
                lock.acquire(LOCK_WAIT).orElseThrow(() -> new StoreException.Busy(own))) {
            saved = onTip(basis, writes, recheck);
        }
        saves.push();
        return saved.board();
    }

    /** How often a save on the tips is read and built anew when a repository moved under it. */
    static final int TIP_ATTEMPTS = 3;

    /** Builds and commits the save on the tips now, under the project's lock the caller holds. */
    private Saved onTip(final Basis basis, final Writes writes, final Recheck recheck) {
        for (int attempt = 1; attempt <= TIP_ATTEMPTS; attempt++) {
            final Snapshot snapshot = atClones();
            basis.unchanged(snapshot.board(), targets(snapshot.board(), writes));
            recheck.rule().accept(Dependencies.of(snapshot.board()));
            final Saved saved = built(snapshot, writes, List.of(), null, null);
            if (saved != null) {
                return saved;
            }
        }
        // Each attempt's commits stood nowhere; nothing of the save is kept.
        throw new StoreException.Busy(repositories.get(0).name());
    }

    /**
     * The items whose own stored state the writes change on the board: each item {@link
     * Writes#targets()} names, but an issue or story only given a worker or priority equal to the
     * board's, since the save leaves an unchanged one unwritten. One the board does not hold is
     * named, so the check refuses it.
     *
     * @param board the board the save is built on
     * @param writes the writes
     * @return the targets' ids, sorted
     */
    static Set<String> targets(final Board board, final Writes writes) {
        final Set<String> targets = new java.util.TreeSet<>(writes.targets());
        writes.workers()
                .forEach(
                        (id, worker) -> {
                            if (board.issue(id).map(issue -> issue.worker() == worker).orElse(false)
                                    && !writes.issues().containsKey(id)
                                    && !writes.issueReasons().containsKey(id)) {
                                targets.remove(id);
                            }
                        });
        writes.priorities()
                .forEach(
                        (id, priority) -> {
                            if (board.story(id)
                                            .map(story -> story.priority().equals(priority))
                                            .orElse(false)
                                    && !writes.stories().containsKey(id)
                                    && !writes.storyReasons().containsKey(id)) {
                                targets.remove(id);
                            }
                        });
        return targets;
    }

    /**
     * How often a result is saved again on a board a check swapped in meanwhile, before the factor
     * {@code retries}.
     */
    private static final int RESULT_ATTEMPTS = 3;

    /**
     * Saves the result as a move is saved, on the board as the remotes hold it now: each issue's
     * file, its repository's index and the stories index, every commit read back before it stands.
     */
    @Override
    public Board saveResult(final StageResult result) {
        final Map<String, String> moves = new LinkedHashMap<>();
        result.issues().forEach(issue -> moves.put(issue.id(), issue.to()));
        result.verdicts().forEach(verdict -> moves.put(verdict.id(), verdict.to()));
        final Writes writes = new Writes(moves, Map.of());
        final String own = repositories.get(0).name();
        for (int attempt = 1; ; attempt++) {
            // A hand-in waits a bounded time, so a long check answers it try later, never hangs it.
            final Board board =
                    refreshed(
                            lock.acquire(lockWait).orElseThrow(() -> new StoreException.Busy(own)));
            try {
                return saved(board.revision(), writes, List.of(), null, result).board();
            } catch (final StoreException.StaleRevision e) {
                // A check swapped the board between the read and the save; the result is not stale.
                if (attempt >= resultAttempts) {
                    throw e;
                }
            }
        }
    }

    /**
     * Adds the issue as a move is saved: its file and its repository's index in one commit, read
     * back before it stands.
     */
    @Override
    public NewIssue.Added createIssue(final Revision revision, final NewIssue issue) {
        if (!issue.labels().isEmpty()) {
            // The work format holds no labels; refused before anything is written.
            throw new UnsupportedOperationException(NOT_OFFERED);
        }
        if (repositories.stream().noneMatch(r -> r.name().equals(issue.repository()))) {
            throw new StoreException.NotSavable(
                    "", issue.repository() + " is no repository of the project");
        }
        final Saved saved = saved(revision, NO_WRITES, List.of(issue), null, null);
        return new NewIssue.Added(addedId(saved, issue.repository()), saved.board());
    }

    /**
     * Adds the idea as one save: its story in the own repository and each of its issues in its
     * repository, every commit built and read back before any stands; the story and an issue of the
     * own repository share its one commit.
     */
    @Override
    public NewIdea.Added createIdea(final Revision revision, final NewIdea idea) {
        final Set<String> named = new HashSet<>();
        for (final NewIssue issue : idea.issues()) {
            if (repositories.stream().noneMatch(r -> r.name().equals(issue.repository()))) {
                throw new StoreException.NotSavable(
                        "", issue.repository() + " is no repository of the project");
            }
            if (!named.add(issue.repository())) {
                throw new StoreException.NotSavable(
                        "", "the idea names " + issue.repository() + " twice");
            }
        }
        final Saved saved = saved(revision, NO_WRITES, idea.issues(), idea, null);
        final String story = saved.story();
        if (story == null) {
            throw new IllegalStateException("a save of an idea gave its story no id");
        }
        return new NewIdea.Added(
                story,
                idea.issues().stream().map(issue -> addedId(saved, issue.repository())).toList(),
                saved.board());
    }

    private static String addedId(final Saved saved, final String repository) {
        final String id = saved.added().get(repository);
        if (id == null) {
            throw new IllegalStateException("a save of a new issue gave it no id");
        }
        return id;
    }

    /**
     * A save's board, and the ids it gave what it added.
     *
     * @param board the board after the save
     * @param added each new issue's id, by its repository
     * @param story the new story's id, if it added one
     */
    private record Saved(Board board, Map<String, String> added, @Nullable String story) {}

    private Saved saved(
            final Revision revision,
            final Writes writes,
            final List<NewIssue> ideas,
            final @Nullable NewIdea story,
            final @Nullable StageResult result) {
        final Saved saved = committed(revision, writes, ideas, story, result);
        saves.push();
        return saved;
    }

    private Saved committed(
            final Revision revision,
            final Writes writes,
            final List<NewIssue> ideas,
            final @Nullable NewIdea story,
            final @Nullable StageResult result) {
        final String own = repositories.get(0).name();
        final ProjectLock.Held held =
                lock.acquire(lockWait).orElseThrow(() -> new StoreException.Busy(own));
        try (held) {
            requireActive();
            final Snapshot snapshot = current.get();
            if (snapshot == null || !snapshot.board().revision().equals(revision)) {
                throw new StoreException.StaleRevision(
                        snapshot == null ? "" : snapshot.board().revision().value());
            }
            final Saved saved = built(snapshot, writes, ideas, story, result);
            if (saved == null) {
                throw new StoreException.StaleRevision(revision(tips()));
            }
            return saved;
        }
    }

    /**
     * Builds the save on the snapshot and commits it, under the project's lock the caller holds.
     *
     * @return what it saved, or {@code null} when a repository no longer stands at the snapshot's
     *     commit and nothing was kept
     */
    private @Nullable Saved built(
            final Snapshot snapshot,
            final Writes writes,
            final List<NewIssue> ideas,
            final @Nullable NewIdea story,
            final @Nullable StageResult result) {
        final String own = repositories.get(0).name();
        final Map<String, Map<String, StageResult.ForIssue>> results =
                result == null ? Map.of() : results(snapshot, result);
        final Map<String, Map<String, StageResult.Verdict>> verdicts =
                result == null ? Map.of() : verdicts(snapshot, result);
        final Map<String, Map<String, String>> issues = byRepository(snapshot, writes);
        final Map<String, String> stories = storyHeads(snapshot, writes);
        final Map<String, Map<String, Worker>> workers = workerHeads(snapshot, writes);
        final Map<String, String> priorities = priorityHeads(snapshot, writes);
        if (issues.isEmpty()
                && stories.isEmpty()
                && workers.isEmpty()
                && priorities.isEmpty()
                && ideas.isEmpty()
                && story == null) {
            return new Saved(snapshot.board(), Map.of(), null);
        }
        final Path scratch;
        try {
            scratch = remote.scratch();
        } catch (final UncheckedIOException e) {
            throw new StoreException.Unreadable(own, "no directory for the save");
        }
        try {
            return commitLocally(
                    snapshot,
                    new Edits(
                            writes,
                            ideas,
                            story,
                            issues,
                            stories,
                            workers,
                            priorities,
                            results,
                            verdicts),
                    scratch);
        } catch (final GitFailure | UncheckedIOException e) {
            throw new StoreException.Unreadable(own, local(e, scratch));
        } finally {
            deleteScratch(scratch, own);
        }
    }

    /** A scratch directory left behind holds only copies of fetched files; the answer stands. */
    private void deleteScratch(final Path scratch, final String own) {
        try {
            SaveFiles.delete(scratch);
        } catch (final UncheckedIOException e) {
            lastFailure.set(new StoreException.Unreadable(own, local(e, scratch)));
        }
    }

    /** A failure's words with the save's scratch directory taken out, so no local path is shown. */
    private static String local(final Throwable thrown, final Path scratch) {
        return GitRunner.scrubbed(withoutScratch(causes(thrown), scratch));
    }

    /**
     * A planning index's fault as a refusal says it: the scratch, secrets and local paths taken
     * out, but an unquoted absolute path left, since a fault names a field by a pointer such as
     * {@code /size}; a property's name it repeats stands in quotes, so a path there goes too.
     *
     * @param fault the index's fault
     * @param scratch the save's scratch directory
     * @return the fault's words
     */
    static String faultWords(final String fault, final Path scratch) {
        return GitRunner.withoutLocalPaths(
                GitRunner.withoutSecrets(withoutScratch(fault, scratch)));
    }

    /** The text with the scratch directory taken out, followed by either separator or alone. */
    private static String withoutScratch(final String text, final Path scratch) {
        return text.replace(scratch + "/", "")
                .replace(scratch + "\\", "")
                .replace(scratch.toString(), "");
    }

    /** Answers Markdown: the Git store's stories and issues are Markdown files. */
    @Override
    public TextFormat textFormat() {
        return TextFormat.MARKDOWN;
    }

    @Override
    public @Nullable String storyState(final List<String> issueStates) {
        final Snapshot snapshot = current.get();
        final Part own = snapshot == null ? null : snapshot.parts().get(repositories.get(0).name());
        final org.fuin.porelo.planner.store.git.stories.Workflow workflow =
                own == null ? null : own.workflow();
        if (workflow == null) {
            throw new IllegalStateException("No board was read yet");
        }
        // An issue in a state the workflow does not know is left out, as the rule leaves it.
        return workflow.storyState(
                null,
                issueStates.stream().filter(state -> workflow.states().contains(state)).toList());
    }

    /** Each written issue's file and new state, by repository; every issue checked savable. */
    private Map<String, Map<String, String>> byRepository(
            final Snapshot snapshot, final Writes writes) {
        final Map<String, Map<String, String>> files = new LinkedHashMap<>();
        for (final Map.Entry<String, String> write : writes.issues().entrySet()) {
            final String id = write.getKey();
            final Issue issue =
                    snapshot.board()
                            .issue(id)
                            .orElseThrow(() -> new StoreException.NoSuchIssue(id));
            final String name = issue.repository();
            final String path = of(snapshot.parts(), name).paths().get(id);
            if (path == null) {
                throw new StoreException.NotSavable(
                        id, "its file is gone and only its index row is left");
            }
            files.computeIfAbsent(name, key -> new LinkedHashMap<>()).put(path, write.getValue());
        }
        return files;
    }

    /**
     * Each changed worker's issue file and its worker, by repository; every one checked savable
     * before anything is written, an unchanged one left out.
     */
    private Map<String, Map<String, Worker>> workerHeads(
            final Snapshot snapshot, final Writes writes) {
        final org.fuin.porelo.planner.store.git.stories.Workflow workflow =
                project(of(snapshot.parts(), repositories.get(0).name()));
        final Map<String, Map<String, Worker>> files = new LinkedHashMap<>();
        for (final Map.Entry<String, Worker> write : writes.workers().entrySet()) {
            final String id = write.getKey();
            final Issue issue =
                    snapshot.board()
                            .issue(id)
                            .orElseThrow(
                                    () ->
                                            new StoreException.NotSavable(
                                                    id, "it is not on the board"));
            if (issue.parent() != null) {
                throw new StoreException.NotSavable(
                        id, "a sub-issue is worked as its parent " + issue.parent() + " is");
            }
            final String state = writes.issues().get(id);
            if (state != null && workflow.states().contains(state) && workflow.closed(state)) {
                throw new StoreException.NotSavable(
                        id, "the same save closes it, and its file goes");
            }
            if (issue.worker() == write.getValue()) {
                continue;
            }
            final String name = issue.repository();
            final String path = of(snapshot.parts(), name).paths().get(id);
            if (path == null) {
                throw new StoreException.NotSavable(
                        id, "its file is gone and only its index row is left");
            }
            files.computeIfAbsent(name, key -> new LinkedHashMap<>()).put(path, write.getValue());
        }
        return files;
    }

    /**
     * What one save edits: the writes asked for, new issues and a new story, and the files they
     * change.
     *
     * @param writes the writes asked for
     * @param ideas the new issues, each of another repository
     * @param story the idea whose story is added, if one is
     * @param issues each moved issue's file and new state, by repository
     * @param stories each story's file and new stated state, empty where it goes
     * @param workers each changed worker's issue file and worker, by repository
     * @param priorities each changed priority's story file and priority
     * @param results each result's issue file and result, by repository
     * @param verdicts each readiness verdict's issue file and verdict, by repository
     */
    private record Edits(
            Writes writes,
            List<NewIssue> ideas,
            @Nullable NewIdea story,
            Map<String, Map<String, String>> issues,
            Map<String, String> stories,
            Map<String, Map<String, Worker>> workers,
            Map<String, String> priorities,
            Map<String, Map<String, StageResult.ForIssue>> results,
            Map<String, Map<String, StageResult.Verdict>> verdicts) {}

    /**
     * Each readiness verdict's issue file and verdict, by repository; every issue checked on the
     * board, in the state the check completes and moving to an open state before anything is
     * written.
     */
    private Map<String, Map<String, StageResult.Verdict>> verdicts(
            final Snapshot snapshot, final StageResult result) {
        final org.fuin.porelo.planner.store.git.stories.Workflow workflow =
                project(of(snapshot.parts(), repositories.get(0).name()));
        final Map<String, Map<String, StageResult.Verdict>> files = new LinkedHashMap<>();
        for (final StageResult.Verdict verdict : result.verdicts()) {
            final String id = verdict.id();
            final Issue issue =
                    snapshot.board()
                            .issue(id)
                            .orElseThrow(() -> new StoreException.NoSuchIssue(id));
            if (!issue.state().equals(verdict.from())) {
                throw new StoreException.NotSavable(
                        id,
                        "it stands in " + issue.state() + ", not in the state the stage completes");
            }
            if (!workflow.states().contains(verdict.to()) || workflow.closed(verdict.to())) {
                throw new StoreException.NotSavable(
                        id, "a result moves it to an open state of the workflow only");
            }
            final String path = of(snapshot.parts(), issue.repository()).paths().get(id);
            if (path == null) {
                throw new StoreException.NotSavable(
                        id, "its file is gone and only its index row is left");
            }
            files.computeIfAbsent(issue.repository(), key -> new LinkedHashMap<>())
                    .put(path, verdict);
        }
        return files;
    }

    /**
     * Each result's issue file and result, by repository; every issue checked on the board, in the
     * state the stage completes and moving to an open state before anything is written.
     */
    private Map<String, Map<String, StageResult.ForIssue>> results(
            final Snapshot snapshot, final StageResult result) {
        final org.fuin.porelo.planner.store.git.stories.Workflow workflow =
                project(of(snapshot.parts(), repositories.get(0).name()));
        final Map<String, Map<String, StageResult.ForIssue>> files = new LinkedHashMap<>();
        for (final StageResult.ForIssue given : result.issues()) {
            final String id = given.id();
            final Issue issue =
                    snapshot.board()
                            .issue(id)
                            .orElseThrow(() -> new StoreException.NoSuchIssue(id));
            if (!issue.state().equals(given.from())) {
                throw new StoreException.NotSavable(
                        id,
                        "it stands in " + issue.state() + ", not in the state the stage completes");
            }
            if (!workflow.states().contains(given.to()) || workflow.closed(given.to())) {
                throw new StoreException.NotSavable(
                        id, "a result moves it to an open state of the workflow only");
            }
            final String path = of(snapshot.parts(), issue.repository()).paths().get(id);
            if (path == null) {
                throw new StoreException.NotSavable(
                        id, "its file is gone and only its index row is left");
            }
            files.computeIfAbsent(issue.repository(), key -> new LinkedHashMap<>())
                    .put(path, given);
        }
        return files;
    }

    /**
     * Each changed priority's story file and its priority; every story checked on the board and
     * savable before anything is written, an unchanged one left out.
     */
    private Map<String, String> priorityHeads(final Snapshot snapshot, final Writes writes) {
        final Part own = of(snapshot.parts(), repositories.get(0).name());
        final Map<String, String> files = new LinkedHashMap<>();
        for (final Map.Entry<String, String> write : writes.priorities().entrySet()) {
            final String id = write.getKey();
            final org.fuin.porelo.planner.store.Story story =
                    snapshot.board()
                            .story(id)
                            .orElseThrow(() -> new StoreException.NoSuchStory(id));
            if (story.priority().equals(write.getValue())) {
                continue;
            }
            final String path = own.paths().get(Part.story(id));
            if (path == null) {
                throw new StoreException.NoSuchStory(id);
            }
            files.put(path, write.getValue());
        }
        return files;
    }

    /**
     * Whether the story names no issue that is not rejected, as the board read before the save
     * holds them, and so has none whose state it could follow.
     */
    private static boolean withoutIssues(
            final Snapshot snapshot,
            final String id,
            final org.fuin.porelo.planner.store.git.stories.@Nullable Workflow workflow) {
        final Board board = snapshot.board();
        return board.story(id)
                .map(
                        story ->
                                story.issues().stream()
                                        .map(board::issue)
                                        .flatMap(Optional::stream)
                                        .noneMatch(
                                                issue ->
                                                        workflow == null
                                                                || !workflow.states()
                                                                        .contains(issue.state())
                                                                || !workflow.rejected(
                                                                        issue.state())))
                .orElse(false);
    }

    /**
     * Each written story's file and its new stated state: a closed state is stated, which closes
     * it; an open one removes the stated state, which reopens it to follow its issues. A story
     * without issues left, or with only rejected ones, has none to follow, so its head states the
     * open state it is moved to.
     */
    private Map<String, String> storyHeads(final Snapshot snapshot, final Writes writes) {
        final Part own = of(snapshot.parts(), repositories.get(0).name());
        final org.fuin.porelo.planner.store.Workflow workflow = snapshot.board().workflow();
        final Map<String, String> files = new LinkedHashMap<>();
        final Map<String, String> states = new LinkedHashMap<>();
        writes.stories()
                .forEach(
                        (id, state) ->
                                states.put(
                                        id,
                                        workflow.closed().contains(state)
                                                        || withoutIssues(
                                                                snapshot, id, own.workflow())
                                                ? state
                                                : ""));
        for (final Map.Entry<String, String> write : states.entrySet()) {
            final String id = write.getKey();
            final String path = own.paths().get(Part.story(id));
            if (path == null) {
                throw new StoreException.NoSuchStory(id);
            }
            files.put(path, write.getValue());
        }
        return files;
    }

    /**
     * Commits the edits in the planner's own clones.
     *
     * @return what it saved, or {@code null} when a repository no longer stands at the snapshot's
     *     commit, so no commit was kept
     */
    private @Nullable Saved commitLocally(
            final Snapshot snapshot, final Edits edits, final Path scratch) {
        final Writes writes = edits.writes();
        final Map<String, Map<String, String>> issues = edits.issues();
        final Map<String, String> stories = edits.stories();
        final Map<String, Map<String, Worker>> workers = edits.workers();
        final Map<String, String> priorities = edits.priorities();
        final String own = repositories.get(0).name();
        final org.fuin.porelo.planner.store.git.stories.Workflow workflow =
                project(of(snapshot.parts(), own));
        final Map<String, Map<String, String>> before = new LinkedHashMap<>();
        for (final Repository repository : repositories) {
            final String name = repository.name();
            try {
                before.put(
                        name,
                        SaveFiles.write(
                                remote,
                                name,
                                of(snapshot.commits(), name),
                                scratch.resolve(Ids.name(name))));
            } catch (final GitFailure | IllegalArgumentException e) {
                throw refusal(name, e);
            }
        }
        final Map<String, IdeaFile.Written> added = new LinkedHashMap<>();
        final Map<String, Worker> addedWorkers = new LinkedHashMap<>();
        for (final NewIssue idea : edits.ideas()) {
            added.put(idea.repository(), idea(snapshot, idea, scratch));
            addedWorkers.put(idea.repository(), idea.worker());
        }
        final NewIdea newStory = edits.story();
        final StoryFile.Written story =
                newStory == null ? null : story(snapshot, newStory, added, scratch);
        // Written before the indexes, which read the heads; a worker leaves every index alone.
        workers.forEach(
                (name, heads) ->
                        heads.forEach(
                                (path, worker) ->
                                        setWorker(
                                                snapshot,
                                                name,
                                                scratch.resolve(name),
                                                path,
                                                worker)));
        final Set<String> indexed = new java.util.LinkedHashSet<>(issues.keySet());
        indexed.addAll(added.keySet());
        final Map<String, List<String>> rewritten = new LinkedHashMap<>();
        for (final String name : indexed) {
            final Map<String, String> moved = issues.getOrDefault(name, Map.of());
            final Path root = scratch.resolve(name);
            final Map<String, StageResult.ForIssue> results =
                    edits.results().getOrDefault(name, Map.of());
            final Map<String, StageResult.Verdict> verdicts =
                    edits.verdicts().getOrDefault(name, Map.of());
            final Set<String> numbers =
                    results.isEmpty() && verdicts.isEmpty()
                            ? Set.of()
                            : indexed(root, name, workflow);
            for (final Map.Entry<String, String> head : moved.entrySet()) {
                final StageResult.ForIssue result = results.get(head.getKey());
                final StageResult.Verdict verdict = verdicts.get(head.getKey());
                edit(
                        snapshot,
                        name,
                        root,
                        head.getKey(),
                        text ->
                                result != null
                                        ? ResultText.apply(text, result, workflow, numbers)
                                        : verdict != null
                                                ? ResultText.verdict(
                                                        text, verdict, workflow, numbers)
                                                : HeadEdit.issueState(text, head.getValue()));
            }
            final List<String> heads = written(moved.keySet(), added, name);
            heads.addAll(workers.getOrDefault(name, Map.of()).keySet());
            final List<String> written =
                    new ArrayList<>(writeIndex(snapshot, name, root, scratch, heads));
            written.addAll(recordMoves(snapshot, writes, name, root, moved));
            final List<String> settled = settled(snapshot, moved);
            if (!settled.isEmpty()) {
                // The row is written from the head first, then outlives the file it was read from.
                for (final String path : settled) {
                    settle(snapshot, name, root, path);
                }
                written.addAll(writeIndex(snapshot, name, root, scratch, heads));
            }
            rewritten.put(name, written);
        }
        final Path ownRoot = scratch.resolve(own);
        final Set<String> storyFiles = new java.util.LinkedHashSet<>(stories.keySet());
        storyFiles.addAll(priorities.keySet());
        // A story moved and given a priority in one save is edited once, with both.
        for (final String path : storyFiles) {
            final String state = stories.get(path);
            final String priority = priorities.get(path);
            edit(
                    snapshot,
                    own,
                    ownRoot,
                    path,
                    text -> {
                        final String stated =
                                state == null
                                        ? text
                                        : HeadEdit.storyState(text, state.isEmpty() ? null : state);
                        return priority == null ? stated : HeadEdit.storyPriority(stated, priority);
                    });
        }
        // A worker alone changes no row of the stories index, so it leaves the own repository be.
        final boolean storiesIndexed =
                !issues.isEmpty() || !storyFiles.isEmpty() || !added.isEmpty() || story != null;
        if (storiesIndexed && Files.isDirectory(ownRoot.resolve("stories"))) {
            final org.fuin.porelo.planner.store.git.stories.StoriesIndex.Result index;
            try {
                index =
                        // As the board reads the stories, so one it warns about refuses no save.
                        org.fuin.porelo.planner.store.git.stories.StoriesIndex.writeForBoard(
                                ownRoot.resolve("stories"),
                                org.fuin.porelo.planner.store.git.stories.IssueSource.localForBoard(
                                        ownRoot, project(of(snapshot.parts(), own))));
            } catch (final IOException | UncheckedIOException e) {
                throw new StoreException.Unreadable(own, local(e, scratch));
            } catch (final IllegalArgumentException e) {
                // A project.yml the library refuses, such as one naming a central it does not take.
                throw new StoreException.NotSavable("", local(e, scratch));
            }
            final List<String> edited = new ArrayList<>(storyFiles);
            issues.values().forEach(heads -> edited.addAll(heads.keySet()));
            workers.values().forEach(heads -> edited.addAll(heads.keySet()));
            added.values().forEach(issue -> edited.add(issue.path()));
            if (story != null) {
                edited.add(story.path());
            }
            refuseFaults(snapshot, own, edited, index.faults(), scratch);
            rewritten
                    .computeIfAbsent(own, key -> new ArrayList<>())
                    .addAll(relative(ownRoot, index.written()));
        }
        if (story != null) {
            storyReadsBack(snapshot, ownRoot, story);
        }
        final Map<String, String> subjects = new LinkedHashMap<>();
        final Map<String, List<String>> changed = new LinkedHashMap<>();
        for (final Repository repository : repositories) {
            final String name = repository.name();
            final Map<String, String> edited = issues.getOrDefault(name, Map.of());
            // The heads edited and every file the index library rewrote, the story texts too.
            final Map<String, Worker> set = workers.getOrDefault(name, Map.of());
            final List<String> heads = written(edited.keySet(), added, name);
            heads.addAll(set.keySet());
            heads.addAll(rewritten.getOrDefault(name, List.of()));
            if (name.equals(own)) {
                heads.addAll(storyFiles);
                if (story != null) {
                    heads.add(story.path());
                }
            }
            final List<String> paths =
                    SaveFiles.changed(scratch.resolve(name), of(before, name), heads);
            if (paths.isEmpty()) {
                continue;
            }
            final Map<String, String> movedIssues = new LinkedHashMap<>();
            writes.issues()
                    .forEach(
                            (id, state) -> {
                                final String path = of(snapshot.parts(), name).paths().get(id);
                                if (path != null && edited.containsKey(path)) {
                                    movedIssues.put(id, state);
                                }
                            });
            final Map<String, String> movedStories =
                    name.equals(own) ? stories : Map.<String, String>of();
            subjects.put(
                    name,
                    SaveFiles.subject(
                            movedIssues,
                            movedStories,
                            set.size(),
                            name.equals(own) ? priorities.size() : 0,
                            added.containsKey(name) || (name.equals(own) && story != null),
                            paths));
            changed.put(name, paths);
        }
        final Map<String, String> made = new LinkedHashMap<>();
        final Map<String, Part> after = new LinkedHashMap<>(snapshot.parts());
        for (final Map.Entry<String, List<String>> entry : changed.entrySet()) {
            final String name = entry.getKey();
            try {
                final String commit =
                        remote.commit(
                                name,
                                of(snapshot.commits(), name),
                                scratch.resolve(name),
                                entry.getValue(),
                                of(subjects, name));
                readBack(name, commit, scratch.resolve(name), entry.getValue());
                final Part part =
                        reader.read(
                                repository(name),
                                commit,
                                own(repository(name)) ? null : project(of(snapshot.parts(), own)));
                final IdeaFile.Written issue = added.get(name);
                if (issue != null) {
                    readsBack(name, part, issue, of(addedWorkers, name));
                }
                if (story != null && name.equals(own)) {
                    storyReadsBack(name, part, story);
                }
                workersReadBack(snapshot, name, part, workers.getOrDefault(name, Map.of()));
                resultsReadBack(name, part, edits.results().getOrDefault(name, Map.of()));
                verdictsReadBack(name, part, edits.verdicts().getOrDefault(name, Map.of()));
                after.put(name, part);
                made.put(name, commit);
            } catch (final GitFailure e) {
                throw refusal(name, e);
            }
        }
        // The whole board after the save reads before anything leaves.
        final Map<String, String> all = new LinkedHashMap<>(snapshot.commits());
        all.putAll(made);
        board(all, after);
        final Map<String, String> parents = new LinkedHashMap<>();
        made.keySet().forEach(name -> parents.put(name, of(snapshot.commits(), name)));
        // The answer stands once the commits do; the pushes follow in the background.
        if (!saves.record(parents, made)) {
            return null;
        }
        final Map<String, String> ids = new LinkedHashMap<>();
        added.forEach((name, issue) -> ids.put(name, issue.id()));
        return new Saved(
                swapAfter(snapshot, all, after).board(),
                ids,
                story == null ? null : story.head().id());
    }

    /**
     * Adds a move line to the stage records of each issue the save moves in a repository, in the
     * save's copy of it.
     *
     * @return the record files written, by their paths in the repository
     */
    private List<String> recordMoves(
            final Snapshot snapshot,
            final Writes writes,
            final String name,
            final Path root,
            final Map<String, String> moved) {
        final org.fuin.porelo.planner.store.git.stories.Workflow workflow =
                project(of(snapshot.parts(), repositories.get(0).name()));
        final String commit = of(snapshot.commits(), name);
        final Instant at = clock.instant();
        final List<String> written = new ArrayList<>();
        for (final Map.Entry<String, String> write : writes.issues().entrySet()) {
            final String id = write.getKey();
            final String path = of(snapshot.parts(), name).paths().get(id);
            final Issue issue = snapshot.board().issue(id).orElse(null);
            if (path == null
                    || !moved.containsKey(path)
                    || issue == null
                    || issue.state().equals(write.getValue())
                    // A move that repairs a state the workflow lacks has no state it leaves that
                    // a record can name; its head and index carry the repair.
                    || !workflow.states().contains(issue.state())
                    || !StageRecords.recorded(id)) {
                continue;
            }
            final String stats = StageRecords.path(id);
            final String text;
            try {
                text =
                        StageRecords.move(
                                remote.read(name, commit, stats).orElse(null),
                                id,
                                issue.size(),
                                issue.state(),
                                write.getValue(),
                                at,
                                workflow);
            } catch (final GitFailure e) {
                throw refusal(name, e);
            } catch (final IllegalArgumentException e) {
                throw new StoreException.NotSavable(
                        id, stats + " cannot take the move: " + e.getMessage());
            }
            try {
                final Path file = root.resolve(RepoPath.checked(stats));
                Files.createDirectories(file.getParent());
                Files.writeString(file, text, StandardCharsets.UTF_8);
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
            written.add(stats);
        }
        return written;
    }

    /** Writes the new issue's file in the save's copy of its repository. */
    private IdeaFile.Written idea(
            final Snapshot snapshot, final NewIssue idea, final Path scratch) {
        final String own = repositories.get(0).name();
        try {
            return IdeaFile.write(
                    scratch.resolve(idea.repository()),
                    scratch.resolve(own),
                    idea.repository().equals(own),
                    idea,
                    project(of(snapshot.parts(), own)));
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable("", local(e, scratch));
        } catch (final IOException e) {
            throw new StoreException.Unreadable(idea.repository(), local(e, scratch));
        }
    }

    /** The heads a save wrote in a repository: those it edited, and a new issue's file. */
    private static List<String> written(
            final java.util.Collection<String> edited,
            final Map<String, IdeaFile.Written> added,
            final String name) {
        final List<String> heads = new ArrayList<>(edited);
        final IdeaFile.Written issue = added.get(name);
        if (issue != null) {
            heads.add(issue.path());
        }
        return heads;
    }

    /**
     * Writes the new story's file in the save's copy of the own repository, naming each new issue,
     * a reference the story's schema would refuse refused before anything is committed.
     */
    private StoryFile.Written story(
            final Snapshot snapshot,
            final NewIdea idea,
            final Map<String, IdeaFile.Written> added,
            final Path scratch) {
        final String own = repositories.get(0).name();
        final List<String> references = new ArrayList<>();
        try {
            for (final NewIssue issue : idea.issues()) {
                references.add(
                        StoryHead.reference(
                                issue.repository(), of(added, issue.repository()).id()));
            }
            return StoryFile.write(
                    scratch.resolve(own),
                    idea,
                    references,
                    IdeaFile.state(project(of(snapshot.parts(), own))));
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable("", local(e, scratch));
        } catch (final IOException e) {
            throw new StoreException.Unreadable(own, local(e, scratch));
        }
    }

    /**
     * A new story is committed only once its file, as the stories index completed it, reads back
     * with the head it was written with, its free text unchanged.
     */
    private void storyReadsBack(
            final Snapshot snapshot, final Path ownRoot, final StoryFile.Written story) {
        final String id = story.head().id();
        final StoryHead read;
        try {
            read =
                    StoryHead.read(
                            Files.readString(ownRoot.resolve(story.path()), StandardCharsets.UTF_8),
                            project(of(snapshot.parts(), repositories.get(0).name())));
        } catch (final IOException e) {
            throw new StoreException.Unreadable(
                    repositories.get(0).name(), id + " could not be read");
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(
                    id, "its head is refused: " + GitRunner.scrubbed(e.getMessage()));
        }
        if (!read.equals(story.head())) {
            throw new StoreException.NotSavable(id, "its head does not read back as written");
        }
    }

    /**
     * A new story is pushed only once its commit reads it back naming each new issue, as the board
     * reads it.
     */
    private static void storyReadsBack(
            final String name, final Part part, final StoryFile.Written story) {
        final StoryHead head = story.head();
        if (!story.path().equals(part.paths().get(Part.story(head.id())))
                || part.stories().stream()
                        .noneMatch(
                                read ->
                                        read.id().equals(head.id())
                                                && read.title().equals(head.title())
                                                && read.issues().equals(head.issues())
                                                && java.util.Objects.equals(
                                                        read.state(), head.state()))) {
            throw new StoreException.Unreadable(
                    name, "the new story " + head.id() + " does not read back from its commit");
        }
    }

    /**
     * A new issue is pushed only once its commit reads it back in the state and with the worker it
     * was written with.
     */
    private static void readsBack(
            final String name,
            final Part part,
            final IdeaFile.Written written,
            final Worker worker) {
        final String id = written.id();
        if (part.issues().stream()
                .noneMatch(
                        issue ->
                                issue.id().equals(id)
                                        && issue.state().equals(written.state())
                                        && issue.worker() == worker)) {
            throw new StoreException.Unreadable(
                    name, "the new issue " + id + " does not read back from its commit");
        }
    }

    /** A result is pushed only once its commit reads each issue back in its state and size. */
    private static void resultsReadBack(
            final String name, final Part part, final Map<String, StageResult.ForIssue> results) {
        for (final StageResult.ForIssue result : results.values()) {
            if (part.issues().stream()
                    .noneMatch(
                            issue ->
                                    issue.id().equals(result.id())
                                            && issue.state().equals(result.to())
                                            && result.size().equals(issue.size()))) {
                throw new StoreException.Unreadable(
                        name,
                        "the result of " + result.id() + " does not read back from its commit");
            }
        }
    }

    /** A verdict is pushed only once its commit reads each issue back in its new state. */
    private static void verdictsReadBack(
            final String name, final Part part, final Map<String, StageResult.Verdict> verdicts) {
        for (final StageResult.Verdict verdict : verdicts.values()) {
            if (part.issues().stream()
                    .noneMatch(
                            issue ->
                                    issue.id().equals(verdict.id())
                                            && issue.state().equals(verdict.to()))) {
                throw new StoreException.Unreadable(
                        name,
                        "the result of " + verdict.id() + " does not read back from its commit");
            }
        }
    }

    /** A worker is pushed only once its commit reads the issue back with it. */
    private static void workersReadBack(
            final Snapshot snapshot,
            final String name,
            final Part part,
            final Map<String, Worker> workers) {
        for (final Map.Entry<String, Worker> set : workers.entrySet()) {
            final String id = item(snapshot, name, set.getKey());
            if (part.issues().stream()
                    .noneMatch(
                            issue -> issue.id().equals(id) && issue.worker() == set.getValue())) {
                throw new StoreException.Unreadable(
                        name, "the worker of " + id + " does not read back from its commit");
            }
        }
    }

    /**
     * Sets who works an issue in the save's copy of its file, refusing a head that does not read
     * back with it, such as one written several members a line.
     */
    private void setWorker(
            final Snapshot snapshot,
            final String name,
            final Path root,
            final String path,
            final Worker worker) {
        edit(snapshot, name, root, path, text -> HeadEdit.issueWorker(text, worker));
        final org.fuin.porelo.planner.store.git.stories.IssueHead head;
        try {
            // Read as the board reads it: the worker is checked here, not the state it stood in.
            head =
                    org.fuin.porelo.planner.store.git.stories.IssueHead.readForBoard(
                            Files.readString(root.resolve(path), StandardCharsets.UTF_8),
                            project(of(snapshot.parts(), repositories.get(0).name())));
        } catch (final IOException e) {
            throw new StoreException.Unreadable(
                    name, item(snapshot, name, path) + " could not be read");
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(
                    item(snapshot, name, path),
                    "its head does not take the worker: " + e.getMessage());
        }
        if (head == null || !worker.name().equalsIgnoreCase(String.valueOf(head.worker()))) {
            throw new StoreException.NotSavable(
                    item(snapshot, name, path), "its head does not take the worker");
        }
    }

    /** Writes a repository's issue indexes from its heads, refusing what the index refuses. */
    private List<String> writeIndex(
            final Snapshot snapshot,
            final String name,
            final Path root,
            final Path scratch,
            final java.util.Collection<String> heads) {
        final org.fuin.porelo.planner.store.git.stories.IssuesIndex.Result index;
        try {
            index =
                    // As the board reads the heads, so an issue it warns about refuses no save.
                    org.fuin.porelo.planner.store.git.stories.IssuesIndex.writeForBoard(
                            root.resolve("issues"),
                            project(of(snapshot.parts(), repositories.get(0).name())));
        } catch (final IOException | UncheckedIOException e) {
            throw new StoreException.Unreadable(name, local(e, scratch));
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable("", local(e, scratch));
        }
        refuseFaults(snapshot, name, heads, index.faults(), scratch);
        return relative(root, index.written());
    }

    /** The files of the issues a save moves into a closed state, which it settles. */
    private List<String> settled(final Snapshot snapshot, final Map<String, String> heads) {
        final org.fuin.porelo.planner.store.git.stories.Workflow workflow =
                project(of(snapshot.parts(), repositories.get(0).name()));
        return heads.entrySet().stream()
                .filter(head -> workflow.closed(head.getValue()))
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * Settles a closed issue: its row names it without a link to its file, and the file goes, so
     * the row is all that is left of it.
     */
    private static void settle(
            final Snapshot snapshot, final String name, final Path root, final String path) {
        final Path file = root.resolve(path);
        final String id = item(snapshot, name, path);
        final Path index = file.resolveSibling("README.md");
        final String anchor = "<a id=\"" + id.toLowerCase(java.util.Locale.ROOT) + "\"></a>";
        final String linked = anchor + "[" + id + "](" + file.getFileName() + ")";
        try {
            final String text = Files.readString(index, StandardCharsets.UTF_8);
            if (id.isEmpty() || !text.contains(linked)) {
                throw new StoreException.NotSavable(
                        id, "its index row does not stand where the index writes it");
            }
            Files.writeString(index, text.replace(linked, anchor + id), StandardCharsets.UTF_8);
            Files.delete(file);
        } catch (final IOException e) {
            throw new StoreException.Unreadable(name, id + " could not be settled");
        }
    }

    /**
     * The issue numbers of a repository's index as it stood before the save, which a result's text
     * links; an index that cannot be read links none, and the board's own check names it.
     */
    private static Set<String> indexed(
            final Path root,
            final String name,
            final org.fuin.porelo.planner.store.git.stories.Workflow workflow) {
        final Path index = root.resolve("issues").resolve("README.md");
        if (!Files.isRegularFile(index)) {
            return Set.of();
        }
        try {
            return Set.copyOf(
                    org.fuin.porelo.planner.store.git.stories.IssueIndexes.read(
                                    Files.readString(index, StandardCharsets.UTF_8), name, workflow)
                            .keySet());
        } catch (final IOException | IllegalArgumentException e) {
            return Set.of();
        }
    }

    /** Edits one head, a refusal naming the item whose file it is. */
    private static void edit(
            final Snapshot snapshot,
            final String name,
            final Path root,
            final String path,
            final java.util.function.UnaryOperator<String> edit) {
        final Path file = root.resolve(path);
        try {
            Files.writeString(
                    file,
                    edit.apply(Files.readString(file, StandardCharsets.UTF_8)),
                    StandardCharsets.UTF_8);
        } catch (final IllegalArgumentException e) {
            throw new StoreException.NotSavable(
                    item(snapshot, name, path), String.valueOf(e.getMessage()));
        } catch (final IOException e) {
            throw new StoreException.Unreadable(
                    name, item(snapshot, name, path) + " could not be edited");
        }
    }

    /** Refuses the save when the index library finds faults, naming the moved item they concern. */
    private static void refuseFaults(
            final Snapshot snapshot,
            final String name,
            final java.util.Collection<String> edited,
            final List<String> faults,
            final Path scratch) {
        if (faults.isEmpty()) {
            return;
        }
        String item = "";
        for (final String path : edited) {
            final String file = path.substring(path.lastIndexOf('/') + 1);
            // The index names a subgroup's file by its path below issues/, not its name alone.
            final String below = path.substring(path.indexOf('/') + 1);
            if (faults.stream()
                    .anyMatch(
                            fault ->
                                    fault.startsWith(file + ":")
                                            || fault.startsWith(below + ":"))) {
                item = item(snapshot, name, path);
                break;
            }
        }
        throw new StoreException.NotSavable(
                item, "the planning index refuses it: " + faultWords(faults.get(0), scratch));
    }

    /** The id of the issue or story whose file a path is, or empty. */
    private static String item(final Snapshot snapshot, final String name, final String path) {
        final Part part = snapshot.parts().get(name);
        if (part == null) {
            return "";
        }
        return part.paths().entrySet().stream()
                .filter(entry -> entry.getValue().equals(path))
                .map(Map.Entry::getKey)
                .map(
                        key ->
                                key.startsWith(Part.story(""))
                                        ? key.substring(Part.story("").length())
                                        : key)
                .findFirst()
                .orElse("");
    }

    private static List<String> relative(final Path root, final List<Path> written) {
        return written.stream()
                .map(path -> root.relativize(path.toAbsolutePath().normalize()))
                .filter(path -> !path.startsWith(".."))
                .map(path -> path.toString().replace('\\', '/'))
                .toList();
    }

    private Repository repository(final String name) {
        return repositories.stream().filter(r -> r.name().equals(name)).findFirst().orElseThrow();
    }

    /** Every repository's commit as its board is read now: its last save, or what was fetched. */
    private Map<String, String> tips() {
        final Map<String, String> tips = new LinkedHashMap<>();
        for (final Repository repository : repositories) {
            saves.tip(repository.name()).ifPresent(tip -> tips.put(repository.name(), tip));
        }
        return tips;
    }

    /** The board after a save, its changed repositories as read from their new commits. */
    private Snapshot swapAfter(
            final Snapshot snapshot,
            final Map<String, String> commits,
            final Map<String, Part> after) {
        final Map<String, Part> parts = new LinkedHashMap<>(snapshot.parts());
        for (final Repository repository : repositories) {
            final String name = repository.name();
            if (!of(commits, name).equals(snapshot.commits().get(name))) {
                parts.put(name, of(after, name));
            }
        }
        return swap(commits, parts, snapshot.checked());
    }

    /** A commit is pushed only once it holds exactly what the save wrote. */
    private void readBack(
            final String name, final String commit, final Path root, final List<String> paths) {
        for (final String path : paths) {
            final Path file = root.resolve(path);
            if (!Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                if (remote.read(name, commit, path).isPresent()) {
                    throw new StoreException.Unreadable(
                            name, path + " is still there though the save deleted it");
                }
                continue;
            }
            final String wrote;
            try {
                wrote = Files.readString(file, StandardCharsets.UTF_8);
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
            if (!remote.read(name, commit, path).orElse("").equals(wrote)) {
                throw new StoreException.Unreadable(
                        name, path + " reads back otherwise than the save wrote it");
            }
        }
    }

    private String revision(final Map<String, String> commits) {
        return revision(repositories.stream().map(Repository::name).toList(), commits);
    }

    /**
     * The revision of the repositories' commits: the SHA-256 of each one's {@code <name>@<commit>},
     * 64 hexadecimal characters however many repositories the project has, since the window keeps
     * it and sends it back as a header.
     *
     * @param names the repositories, in the project's order
     * @param commits each one's commit
     * @return the revision's text
     */
    static String revision(final List<String> names, final Map<String, String> commits) {
        final String text =
                names.stream()
                        .map(name -> name + "@" + of(commits, name))
                        .collect(Collectors.joining(" "));
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("every Java has SHA-256", e);
        }
    }

    @Override
    public void retire() {
        retired.set(true);
        saves.stop();
    }

    /** Refuses a store retired while a read waited on the project's lock. */
    private void requireActive() {
        if (retired.get()) {
            throw new StoreException.Unreadable(
                    repositories.get(0).name(),
                    "the project was given anew while this read waited");
        }
    }

    /**
     * Registers a listener told of every new board in the order the boards were held, by one thread
     * at a time, so the last board it got is the one held.
     *
     * @param listener the listener
     */
    public void listen(final Consumer<Board> listener) {
        listeners.add(listener);
    }

    /**
     * Answers why the last check in the background failed.
     *
     * @return the failure, or empty when it succeeded
     */
    public Optional<StoreException> lastFailure() {
        return Optional.ofNullable(lastFailure.get());
    }

    /** Every message down the chain of causes, so the first fault is not lost behind a wrapper. */
    private static String causes(final Throwable thrown) {
        final StringBuilder text = new StringBuilder(String.valueOf(thrown.getMessage()));
        for (Throwable cause = thrown.getCause(); cause != null; cause = cause.getCause()) {
            text.append(": ").append(cause.getMessage());
        }
        return text.toString();
    }

    private Optional<Snapshot> fromClones() {
        try (ProjectLock.Held held = lock.acquire()) {
            requireActive();
            final Snapshot raced = current.get();
            if (raced != null) {
                return Optional.of(raced);
            }
            final Map<String, String> commits = new LinkedHashMap<>();
            for (final Repository repository : repositories) {
                final Optional<String> fetched = saves.tip(repository.name());
                if (fetched.isEmpty()) {
                    return Optional.empty();
                }
                commits.put(repository.name(), fetched.get());
            }
            final Part ownPart = ownPart(of(commits, repositories.get(0).name()));
            final org.fuin.porelo.planner.store.git.stories.Workflow project = project(ownPart);
            final Map<String, Part> parts =
                    each(
                            repository ->
                                    own(repository)
                                            ? ownPart
                                            : reader.read(
                                                    repository,
                                                    of(commits, repository.name()),
                                                    project));
            // Checked never: the first request starts a check at once.
            return Optional.of(swap(commits, parts, Instant.MIN));
        }
    }

    /** Rebuilds the board after a round of pushes, which tells what became of the saves. */
    private void pushed() {
        // A refresh that swapped the board meanwhile is built on and tried again, until it ends.
        boolean done = false;
        while (!done) {
            final Snapshot snapshot = current.get();
            done = snapshot == null || retired.get() || swappedAfterPush(snapshot);
        }
    }

    /**
     * Rebuilds one board after a round of pushes.
     *
     * @return whether nothing is left to do: the board was swapped, needs no change, or failed
     */
    private boolean swappedAfterPush(final Snapshot snapshot) {
        try {
            // A save made again on another's change, or dropped, is read with the next check.
            final boolean moved =
                    repositories.stream()
                            .anyMatch(
                                    repository ->
                                            !saves.tip(repository.name())
                                                    .equals(
                                                            Optional.ofNullable(
                                                                    snapshot.commits()
                                                                            .get(
                                                                                    repository
                                                                                            .name()))));
            final Board board = board(snapshot.commits(), snapshot.parts());
            if (!moved && board.equals(snapshot.board())) {
                return true;
            }
            final Snapshot next =
                    new Snapshot(
                            board,
                            snapshot.commits(),
                            snapshot.parts(),
                            moved ? Instant.MIN : snapshot.checked());
            synchronized (swapping) {
                if (!current.compareAndSet(snapshot, next)) {
                    return false;
                }
                if (!snapshot.board().equals(board)) {
                    untold.add(board);
                }
            }
            tellUntold();
            return true;
        } catch (final RuntimeException e) {
            lastFailure.set(
                    new StoreException.Unreadable(
                            repositories.get(0).name(), GitRunner.scrubbed(causes(e))));
            return true;
        }
    }

    /** What the board tells of saves whose push failed or that were dropped. */
    private List<String> pushFaults(final Map<String, Part> parts) {
        final List<String> faults = new ArrayList<>();
        for (final Repository repository : repositories) {
            final LocalSaves.PushState state = saves.state().get(repository.name());
            if (state == null) {
                continue;
            }
            switch (state.kind()) {
                case FAILED ->
                        faults.add(
                                repository.name()
                                        + ": a save is not pushed yet and is tried again with the"
                                        + " next check: "
                                        + state.words());
                case DROPPED ->
                        faults.add(
                                repository.name()
                                        + ": a save was dropped, since the remote changed "
                                        + dropped(parts.get(repository.name()), state.dropped())
                                        + " too; move them again");
                case PENDING, PUSHED -> {}
            }
        }
        return faults;
    }

    /** The items whose files a dropped save changed, or its files where they name none. */
    static String dropped(final @Nullable Part part, final List<String> paths) {
        final Set<String> items = new java.util.TreeSet<>();
        final Set<String> known = new HashSet<>();
        if (part != null) {
            part.paths()
                    .forEach(
                            (key, path) -> {
                                if (paths.contains(path)) {
                                    known.add(path);
                                    items.add(
                                            key.startsWith(Part.story(""))
                                                    ? key.substring(Part.story("").length())
                                                    : key);
                                }
                            });
        }
        // A file the dropped save added is on no board; its name still tells its item.
        for (final String path : paths) {
            final java.util.regex.Matcher added = ADDED.matcher(path);
            if (!known.contains(path) && added.matches()) {
                final String story = added.group(1);
                items.add(story != null ? story : added.group(2));
            }
        }
        return items.isEmpty() ? String.join(", ", paths) : String.join(", ", items);
    }

    private Snapshot swap(
            final Map<String, String> commits,
            final Map<String, Part> parts,
            final Instant checked) {
        final Snapshot next =
                new Snapshot(
                        board(commits, parts), Map.copyOf(commits), Map.copyOf(parts), checked);
        synchronized (swapping) {
            final Snapshot previous = current.getAndSet(next);
            if (previous == null || !previous.board().equals(next.board())) {
                untold.add(next.board());
            }
        }
        tellUntold();
        return next;
    }

    /**
     * Tells the listeners the boards lined up, one thread at a time and with no lock held, so a
     * board swapped in later is never told before one swapped in earlier.
     */
    private void tellUntold() {
        RuntimeException failure = null;
        while (!untold.isEmpty() && telling.compareAndSet(false, true)) {
            try {
                for (Board board = untold.poll(); board != null; board = untold.poll()) {
                    for (final Consumer<Board> listener : listeners) {
                        // One listener that fails tells nothing less to the others or to the
                        // boards after it; the first failure is raised once all are told.
                        try {
                            listener.accept(board);
                        } catch (final RuntimeException e) {
                            if (failure == null) {
                                failure = e;
                            } else {
                                failure.addSuppressed(e);
                            }
                        }
                    }
                }
            } finally {
                telling.set(false);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private Board board(final Map<String, String> commits, final Map<String, Part> parts) {
        final String own = repositories.get(0).name();
        final Part ownPart = of(parts, own);
        final org.fuin.porelo.planner.store.git.stories.Workflow read = ownPart.workflow();
        if (read == null) {
            throw new StoreException.WorkflowMissing(own);
        }
        final List<String> faults = new ArrayList<>();
        final List<Issue> found = new ArrayList<>();
        for (final Repository repository : repositories) {
            final String name = repository.name();
            final Part part = of(parts, name);
            faults.addAll(part.faults());
            part.issues()
                    .forEach(
                            issue ->
                                    found.add(
                                            versioned(
                                                    issue,
                                                    name,
                                                    of(commits, name),
                                                    part.paths().get(issue.id()))));
        }
        faults.addAll(pushFaults(parts));
        if (read.storyRule().isEmpty()) {
            faults.add(org.fuin.porelo.planner.core.StoryState.NO_RULE);
        }
        // Every issue read is shown: one the planner cannot place carries why, never left out.
        final Map<String, Long> ids =
                found.stream()
                        .collect(
                                java.util.stream.Collectors.groupingBy(
                                        Issue::id, java.util.stream.Collectors.counting()));
        final List<Issue> issues = new ArrayList<>();
        final Work given = ownPart.work();
        final Work work = given != null ? given : WorkReader.read(null);
        final Workflow workflow;
        try {
            workflow = workflow(read);
        } catch (final IllegalArgumentException e) {
            throw new StoreException.Unreadable(own, String.valueOf(e.getMessage()));
        }
        // A state is set right by a move into a state the person picks; an id twice only by hand.
        final Correction move = Correction.ofState(workflow, work);
        for (final Issue issue : found) {
            final List<Warning> warnings = new ArrayList<>(issue.warnings());
            if (!read.states().contains(issue.state())) {
                warnings.add(Warning.stateOutsideWorkflow().offering(move));
            }
            if (ids.getOrDefault(issue.id(), 0L) > 1) {
                warnings.add(Warning.idTwice(places(parts, issue.id())));
            }
            issues.add(
                    warnings.size() == issue.warnings().size()
                            ? issue
                            : issue.withWarnings(warnings));
        }
        final Revision revision = new Revision(revision(commits));
        try {
            // By repository and id, so a second issue of one id never hides the first.
            final Map<String, List<Issue>> byReference = new LinkedHashMap<>();
            issues.forEach(
                    issue ->
                            byReference
                                    .computeIfAbsent(
                                            issue.repository() + "#" + issue.id(),
                                            key -> new ArrayList<>())
                                    .add(issue));
            final Map<String, Long> storyIds =
                    ownPart.stories().stream()
                            .collect(
                                    java.util.stream.Collectors.groupingBy(
                                            org.fuin.porelo.planner.store.git.stories.Story::id,
                                            java.util.stream.Collectors.counting()));
            final List<Story> stories = new ArrayList<>();
            for (final org.fuin.porelo.planner.store.git.stories.Story story : ownPart.stories()) {
                final Story shown =
                        story(
                                story,
                                byReference,
                                read,
                                storyIds.getOrDefault(story.id(), 0L) > 1,
                                places(ownPart, own, Part.story(story.id())));
                final Version version = ownPart.versions().get(Part.story(story.id()));
                stories.add(version == null ? shown : shown.withVersion(version));
            }
            return new Board(
                    revision,
                    workflow,
                    stories,
                    issues,
                    work,
                    repositories.stream()
                            .map(
                                    repository ->
                                            new org.fuin.porelo.planner.store.ProjectRepository(
                                                    repository.name(), repository.folder()))
                            .toList(),
                    faults);
        } catch (final IllegalArgumentException e) {
            throw new StoreException.Unreadable(own, String.valueOf(e.getMessage()));
        }
    }

    /**
     * An issue with its file's blob id as its version; one only its index row holds, or whose id
     * two files carry, keeps the version over what it reads.
     */
    private Issue versioned(
            final Issue issue,
            final String repository,
            final String commit,
            final @Nullable String path) {
        return path == null
                ? issue
                : remote.object(repository, commit, path)
                        .map(object -> issue.withVersion(new Version(object)))
                        .orElse(issue);
    }

    private static Workflow workflow(
            final org.fuin.porelo.planner.store.git.stories.Workflow read) {
        return read.board();
    }

    /** Where each copy of an issue's id is kept, in the project's order of repositories. */
    private List<String> places(final Map<String, Part> parts, final String id) {
        final List<String> places = new ArrayList<>();
        for (final Repository repository : repositories) {
            final Part part = of(parts, repository.name());
            final long read = part.issues().stream().filter(i -> i.id().equals(id)).count();
            final List<String> files = part.files(id);
            files.forEach(file -> places.add(Warning.place(file, repository.name())));
            // A copy only its index row holds has no file of its own.
            for (long row = files.size(); row < read; row++) {
                places.add(Warning.place(null, repository.name()));
            }
        }
        return places;
    }

    /** Where each file of a story is kept. */
    private static List<String> places(final Part own, final String name, final String key) {
        return own.files(key).stream().map(file -> Warning.place(file, name)).toList();
    }

    /**
     * A story as the board shows it: its issues by repository and id, and its state as the stories
     * index gives it from its issues in states the workflow knows. A story ends by being closed: a
     * closed state its head states stands; while open it follows its issues, never into a close.
     * What cannot be read in it is named by its warnings, never by leaving it out.
     */
    private Story story(
            final org.fuin.porelo.planner.store.git.stories.Story story,
            final Map<String, List<Issue>> issues,
            final org.fuin.porelo.planner.store.git.stories.Workflow workflow,
            final boolean twice,
            final List<String> places) {
        final List<Warning> warnings = new ArrayList<>();
        final List<String> ids = new ArrayList<>();
        final List<String> states = new ArrayList<>();
        // The id of each issue whose state is in states, for the warning naming those behind.
        final List<String> behindIds = new ArrayList<>();
        boolean dropped = false;
        boolean outside = false;
        // An id held by two issues names no one issue: a move reads it as one left for all the
        // board knows, so the story never stands in its own state by the no-issue-left rule.
        boolean doubled = false;
        for (final String reference : story.issues()) {
            final int hash = reference.indexOf('#');
            final List<Issue> found = issues.getOrDefault(reference, List.of());
            if (hash <= 0 || found.isEmpty()) {
                // Read by its number alone, the story would show another repository's issue.
                dropped = true;
                continue;
            }
            final String id = found.getFirst().id();
            if (!ids.contains(id)) {
                ids.add(id);
            }
            if (found.size() > 1) {
                doubled = true;
            }
            for (final Issue issue : found) {
                if (workflow.states().contains(issue.state())) {
                    states.add(issue.state());
                    behindIds.add(issue.id());
                } else {
                    outside = true;
                }
            }
        }
        if (dropped) {
            // Removing the reference would lose the person's link; it is set right by hand.
            warnings.add(Warning.issueOutsideProject(places));
        }
        if (twice) {
            warnings.add(Warning.idTwice(places));
        }
        final String given = story.state();
        // With issues the rule reads only their states, never the stated one; it never closes it.
        final String derived =
                states.isEmpty() || (outside && states.stream().allMatch(workflow::closed))
                        ? null
                        : workflow.storyState(null, states);
        final String state;
        // Whether the state is the one its head gives, rather than one its issues give.
        final boolean stored;
        if (given != null && workflow.states().contains(given) && workflow.closed(given)) {
            // Closed by a move, it stays closed whatever its issues say until a move reopens it.
            state = given;
            stored = true;
        } else if (derived != null) {
            state = derived;
            stored = false;
            workflow.storyRule()
                    .flatMap(rule -> rule.behind(derived, behindIds, states))
                    .ifPresent(warnings::add);
        } else if (given != null && !workflow.states().contains(given)) {
            // A state the workflow lacks stands as stated, and is told.
            state = given;
            stored = true;
            warnings.add(Warning.stateOutsideWorkflow());
        } else if (given != null) {
            // Without issues that tell a state, an open story stands in the state its head states
            // when that comes before building and its issue list is whole, as on a GitHub board;
            // otherwise in the first state, told when the head named another.
            if (!dropped && !outside && !doubled && workflow.board().beforeBuilding(given)) {
                state = given;
                stored = true;
            } else {
                state = workflow.states().get(0);
                stored = false;
                if (!given.equals(state)) {
                    warnings.add(Warning.noState());
                }
            }
        } else {
            // Its issues give no state the workflow knows, and it states none; or the ones that
            // do are all closed while another stands outside the workflow, which counts as open.
            state = "";
            stored = false;
            warnings.add(Warning.noState());
        }
        // A state its head gives is its own stored value, so it counts toward its version; one its
        // issues give does not.
        return new Story(
                story.id(),
                story.title(),
                state,
                stored,
                story.priority(),
                story.size(),
                ids,
                story.body(),
                null,
                !dropped,
                null,
                warnings);
    }

    private static <T> T of(final Map<String, T> map, final String repository) {
        final T value = map.get(repository);
        if (value == null) {
            throw new IllegalStateException("nothing read for " + repository);
        }
        return value;
    }

    private static boolean unchanged(
            final Snapshot old, final Map<String, String> heads, final String name) {
        return of(heads, name).equals(old.commits().get(name));
    }

    /** Reads the project's own repository, which holds the workflow every part is read against. */
    private Part ownPart(final String commit) {
        final Repository own = repositories.get(0);
        try {
            return reader.read(own, commit, null);
        } catch (final RuntimeException e) {
            throw refusal(own.name(), e);
        }
    }

    private org.fuin.porelo.planner.store.git.stories.Workflow project(final Part ownPart) {
        final org.fuin.porelo.planner.store.git.stories.Workflow project = ownPart.workflow();
        if (project == null) {
            throw new StoreException.WorkflowMissing(repositories.get(0).name());
        }
        return project;
    }

    private static boolean sameWorkflow(
            final org.fuin.porelo.planner.store.git.stories.@Nullable Workflow before,
            final org.fuin.porelo.planner.store.git.stories.Workflow now) {
        if (before == now) {
            return true;
        }
        if (before == null
                || !before.states().equals(now.states())
                || !before.phases().equals(now.phases())) {
            return false;
        }
        return now.states().stream()
                .allMatch(
                        state ->
                                before.closed(state) == now.closed(state)
                                        && before.measured(state) == now.measured(state));
    }

    private boolean own(final Repository repository) {
        return repository.name().equals(repositories.get(0).name());
    }

    private <T> Map<String, T> each(final Function<Repository, T> work) {
        final Semaphore permits = new Semaphore(parallel);
        final Map<String, Future<T>> futures = new LinkedHashMap<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (final Repository repository : repositories) {
                futures.put(
                        repository.name(),
                        threads.submit(
                                () -> {
                                    permits.acquire();
                                    try {
                                        return work.apply(repository);
                                    } finally {
                                        permits.release();
                                    }
                                }));
            }
            final Map<String, T> results = new LinkedHashMap<>();
            for (final Map.Entry<String, Future<T>> future : futures.entrySet()) {
                results.put(future.getKey(), answer(future.getKey(), future.getValue()));
            }
            return results;
        }
    }

    private static <T> T answer(final String repository, final Future<T> future) {
        try {
            return future.get();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StoreException.Unreachable(repository, "interrupted");
        } catch (final ExecutionException e) {
            throw refusal(repository, e.getCause());
        }
    }

    static RuntimeException refusal(final String repository, final @Nullable Throwable cause) {
        if (cause instanceof StoreException store) {
            return store;
        }
        if (cause instanceof GitFailure git) {
            return switch (git.kind()) {
                case LOGIN -> new StoreException.CredentialRefused(repository);
                case UNREACHABLE ->
                        new StoreException.Unreachable(
                                repository, String.valueOf(git.getMessage()));
                case FAILED, REJECTED ->
                        new StoreException.Unreadable(repository, String.valueOf(git.getMessage()));
            };
        }
        if (cause instanceof IllegalArgumentException || cause instanceof UncheckedIOException) {
            return new StoreException.Unreadable(
                    repository, GitRunner.scrubbed(cause.getMessage()));
        }
        return new IllegalStateException("reading " + repository + " failed", cause);
    }
}
