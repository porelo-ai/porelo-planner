package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.fuin.porelo.planner.core.Changes;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.ReadProgress;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Tells a project's boards to the windows that follow it, as Server-Sent Events, and fetches the
 * repositories when a window asks.
 */
@RestController
public class EventsController {

    private static final Logger LOG = LoggerFactory.getLogger(EventsController.class);

    /**
     * How long the events request waits for the first board before its stream starts; a refusal
     * within it is answered as problem+json, as before.
     */
    private static final Duration AT_ONCE = Duration.ofSeconds(2);

    /** How often a stream waiting for its first board tells how far the read has come. */
    private static final Duration LOAD_EVERY = Duration.ofSeconds(5);

    /** How long a read told as stopped is waited for to be counted as ended. */
    private static final Duration COUNTED_WITHIN = Duration.ofMillis(250);

    private final WorkService work;

    private final Duration keepAlive;

    private volatile @Nullable AnalysisService analyses;

    /**
     * Makes the controller.
     *
     * @param projects the projects the planner plans
     * @param changes the projects followed
     * @param keepAlive how long the stream may be silent before it sends a keep-alive comment;
     *     refused when it is zero or less
     * @param helds the held items of the tasks, as the place watch read them
     */
    public EventsController(
            final WorkProjects projects,
            final ChangesRegistry changes,
            final Duration keepAlive,
            final TaskHelds helds) {
        this(new WorkService(projects, changes, helds), keepAlive);
    }

    /** Makes the SSE adapter with the application's work service. */
    @Autowired
    public EventsController(
            final WorkService work, @Value("${planner.keep-alive:15s}") final Duration keepAlive) {
        this.work = work;
        this.keepAlive = StoreConfiguration.positive("planner.keep-alive", keepAlive);
    }

    /**
     * Sends the project's analyses on its streams as well.
     *
     * @param analyses the analyses
     */
    @Autowired(required = false)
    void analyses(final AnalysisService analyses) {
        this.analyses = analyses;
    }

    /** Sends each analysis that changed since the stream sent it; none without analyses. */
    private boolean analyses(
            final SseEmitter emitter, final AnalysisFrames frames, final String name)
            throws IOException {
        final @Nullable AnalysisService service = analyses;
        return service != null && frames.send(emitter, service.all(name));
    }

    /** Sends each open analysis that changed since the stream sent it. */
    private boolean openAnalyses(
            final SseEmitter emitter, final AnalysisFrames frames, final String name)
            throws IOException {
        final @Nullable AnalysisService service = analyses;
        return service != null && frames.send(emitter, service.allOpen(name));
    }

    /**
     * Streams the project's board, first at once and then on every change.
     *
     * @param project the project's name
     * @return the stream
     */
    @GetMapping(path = "/projects/{project}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable("project") final String project) {
        final String name = BoardController.name(project);
        // Refused here, before the stream starts, so an unknown project answers problem+json.
        final WorkService.Follow follow = work.follow(name);
        final Instant began = Instant.now();
        final CompletableFuture<Changes.Subscription> first = new CompletableFuture<>();
        Thread.ofVirtual()
                .name("events-first-" + name)
                .start(
                        Traces.carrying(
                                () -> {
                                    try {
                                        first.complete(follow.subscribe());
                                    } catch (final RuntimeException e) {
                                        first.completeExceptionally(e);
                                    }
                                }));
        Changes.@Nullable Subscription ready = null;
        try {
            ready = first.get(AT_ONCE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final ExecutionException e) {
            // A refusal of a quick first read is answered as before the stream starts.
            if (e.getCause() instanceof RuntimeException refused) {
                throw refused;
            }
            throw new IllegalStateException(e.getCause());
        } catch (final TimeoutException e) {
            // A long first read: the stream starts now and tells the read's progress.
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The events request was stopped", e);
        }
        final SseEmitter emitter = new SseEmitter(0L);
        final Changes.Subscription quick = ready;
        if (quick != null) {
            emitter.onCompletion(quick::close);
            emitter.onTimeout(quick::close);
            emitter.onError(any -> quick.close());
            Thread.ofVirtual()
                    .name("events-" + name)
                    .start(() -> send(emitter, quick, follow, name));
            return emitter;
        }
        emitter.onCompletion(() -> first.thenAccept(Changes.Subscription::close));
        emitter.onTimeout(() -> first.thenAccept(Changes.Subscription::close));
        emitter.onError(any -> first.thenAccept(Changes.Subscription::close));
        Thread.ofVirtual()
                .name("events-" + name)
                .start(() -> sendAfterLoad(emitter, first, follow, began, name));
        return emitter;
    }

    /** Tells the read's progress until the first board is there, then streams as before. */
    private void sendAfterLoad(
            final SseEmitter emitter,
            final CompletableFuture<Changes.Subscription> first,
            final WorkService.Follow follow,
            final Instant began,
            final String name) {
        Changes.@Nullable Subscription subscription = null;
        try {
            while (subscription == null) {
                load(emitter, follow, began);
                try {
                    subscription = first.get(LOAD_EVERY.toMillis(), TimeUnit.MILLISECONDS);
                } catch (final TimeoutException e) {
                    // Still reading; the next load event follows.
                }
            }
        } catch (final ExecutionException e) {
            failed(emitter, java.util.Objects.requireNonNullElse(e.getCause(), e));
            return;
        } catch (final IOException | RuntimeException e) {
            LOG.debug("A stream ended while the board was read: {}", LogText.of(e.getMessage()));
            ended(emitter);
            return;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            ended(emitter);
            return;
        }
        send(emitter, subscription, follow, name);
    }

    private static void load(
            final SseEmitter emitter, final WorkService.Follow follow, final Instant began)
            throws IOException {
        final Optional<ReadProgress> progress = follow.reading();
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", "reading");
        data.put("since", progress.map(ReadProgress::since).orElse(began).toString());
        data.put("read", progress.map(ReadProgress::read).orElse(0));
        data.put("total", progress.map(ReadProgress::total).orElse(null));
        data.put("lastRead", progress.map(ReadProgress::lastRead).orElse(null));
        progress.map(ReadProgress::from).ifPresent(from -> data.put("from", from));
        data.put(
                "kind",
                progress.map(ReadProgress::kind)
                        .orElse(ReadProgress.Kind.WHOLE)
                        .name()
                        .toLowerCase(java.util.Locale.ROOT));
        progress.map(ReadProgress::waitsFor).ifPresent(what -> data.put("waitsFor", what));
        emitter.send(SseEmitter.event().name("load").data(data, MediaType.APPLICATION_JSON));
    }

    /** Tells a first read's refusal in the stream that already began, and ends the stream. */
    static void failed(final SseEmitter emitter, final Throwable cause) {
        try {
            emitter.send(
                    SseEmitter.event()
                            .name("load")
                            .data(failure(cause), MediaType.APPLICATION_JSON));
        } catch (final IOException | RuntimeException e) {
            LOG.debug("A stream ended before its refusal: {}", LogText.of(e.getMessage()));
        }
        ended(emitter);
    }

    /**
     * Ends a stream; one the container already ended after an error stays ended, since completing
     * it again throws and would leave a stack trace in the planner's log for every lost window.
     */
    static void ended(final SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (final IllegalStateException e) {
            LOG.debug("A stream was already ended: {}", LogText.of(e.getMessage()));
        }
    }

    /** The load event's data for a read that failed: its problem, words and parameters. */
    private static Map<String, Object> failure(final Throwable cause) {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", "failed");
        data.put(
                "problem",
                cause instanceof StoreException known
                        ? known.getClass().getSimpleName()
                        : "Unreadable");
        data.put(
                "failure",
                cause instanceof StoreException known
                        ? String.valueOf(known.getMessage())
                        : "The board could not be read.");
        // The parameters its problem+json carries, so the window offers a token as it does there.
        if (cause instanceof StoreException.NoForgeAccess refused) {
            final Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("address", refused.subject());
            if (refused.right() != null) {
                parameters.put("right", refused.right());
            }
            data.put("parameters", parameters);
        } else if (cause instanceof StoreException.ItemsDirectoryRefused refused) {
            data.put("parameters", Problems.itemsDirectory(refused));
        } else if (cause instanceof StoreException known) {
            data.put("parameters", Map.of("repository", known.subject()));
        }
        return data;
    }

    /**
     * Tells the stream once that the vault is locked, when the answer just sent says so and the
     * stream was not told yet.
     *
     * @return whether the stream has been told the vault is locked, as of this answer
     */
    private static boolean toldLocked(
            final SseEmitter emitter,
            final org.fuin.porelo.contracts.planner.Board answer,
            final boolean told)
            throws IOException {
        final boolean locked = Boolean.TRUE.equals(answer.vaultLocked());
        if (locked && !told) {
            emitter.send(
                    SseEmitter.event()
                            .name("load")
                            .data(Map.of("state", "vaultLocked"), MediaType.APPLICATION_JSON));
        }
        return locked;
    }

    /**
     * Streams the boards; while the store reads the whole board again, a reload's read or a poll's,
     * it tells the read's progress every few seconds, and that the read ended: with its board, as
     * done, or as failed with its problem, which leaves the stream open. A read's end is told from
     * the reads the registry counted as ended, never from whether a step saw it run: every Reload's
     * read is told once, however quickly it ran, and a poll's read only when its progress was told.
     */
    private void send(
            final SseEmitter emitter,
            final Changes.Subscription subscription,
            final WorkService.Follow follow,
            final String name) {
        try {
            final BoardChanges sent = new BoardChanges();
            final WorkFrames works = new WorkFrames();
            final AnalysisFrames analysisFrames = new AnalysisFrames();
            // The reads ended before the first board are told by that board.
            ChangesRegistry.ReadEnds told = follow.readEnds();
            java.util.List<org.fuin.porelo.contracts.planner.HeldSave> saves = java.util.List.of();
            boolean toldLocked = false;
            org.fuin.porelo.planner.store.@Nullable Board shown = null;
            java.util.Set<String> working = java.util.Set.of();
            // A project given anew in the meantime has closed it; its old board is not sent.
            if (subscription.open()) {
                final FrameAnswers.Answer first = follow.board(subscription.firstFrame());
                sent.send(emitter, first);
                shown = subscription.firstFrame().board();
                working = first.working();
                works.send(emitter, follow.work(shown, working));
                saves = heldSaves(subscription.firstFrame());
                saves(emitter, saves.size());
                toldLocked = toldLocked(emitter, first.board(), false);
                analyses(emitter, analysisFrames, name);
            }
            final Duration step = keepAlive.compareTo(LOAD_EVERY) < 0 ? keepAlive : LOAD_EVERY;
            Instant lastSent = Instant.now();
            // A look right after the first board takes about a second: its progress is told at
            // once, so the window sees it end with done rather than never see it.
            boolean owed = subscription.open() && follow.reading().isPresent();
            if (owed) {
                load(emitter, follow, Instant.now());
                lastSent = Instant.now();
            }
            if (owed) {
                // Only the ends after its progress was told count for the read told.
                told = new ChangesRegistry.ReadEnds(follow.readEnds().all(), told.whole());
            }
            // The last read's end was told at its stop, before the registry counted it.
            boolean late = false;
            // The last step sent a board, which tells a read that ended with it.
            boolean boardBefore = false;
            while (subscription.open()) {
                // The step's end stands, however often the project is told within it.
                final long until = System.nanoTime() + step.toNanos();
                Changes.Told heard;
                do {
                    heard =
                            subscription.nextTold(
                                    Duration.ofNanos(Math.max(0, until - System.nanoTime())));
                    if (heard.frame() == null
                            && heard.told()
                            && shown != null
                            && works.send(emitter, follow.work(shown, working))) {
                        lastSent = Instant.now();
                    }
                    if (heard.frame() == null
                            && heard.told()
                            && shown != null
                            && analyses(emitter, analysisFrames, name)) {
                        lastSent = Instant.now();
                    }
                } while (heard.frame() == null
                        && heard.told()
                        && subscription.open()
                        && System.nanoTime() < until);
                final Optional<Changes.Frame> next = Optional.ofNullable(heard.frame());
                if (!subscription.open()) {
                    break;
                }
                // The count first: a read counted as ended has its failure recorded before.
                ChangesRegistry.ReadEnds ends = follow.readEnds();
                Optional<ChangesRegistry.ReadFailure> failed = follow.lastFailure();
                final boolean readsNow = follow.reading().isPresent();
                if (owed && !readsNow && ends.all() == told.all()) {
                    // The store tells its read stopped a moment before the registry counts its
                    // end and outcome: they are waited for that moment, never a step.
                    ends = counted(follow, told);
                    failed = follow.lastFailure();
                }
                final FrameAnswers.@Nullable Answer answer =
                        next.isPresent() ? follow.board(next.get()) : null;
                boolean changed = false;
                // Told before the board of the same frame: a window that sees a save leave the
                // board's pending
                // saves knows by then that the held list changed, and takes the save as written
                // only once it has
                // read that list.
                if (next.isPresent()) {
                    final var current = heldSaves(next.get());
                    if (!current.equals(saves)) {
                        saves(emitter, current.size());
                        saves = current;
                        changed = true;
                    }
                }
                if (answer != null && sent.send(emitter, answer)) {
                    changed = true;
                    toldLocked = toldLocked(emitter, answer.board(), toldLocked);
                }
                // After the board, whose revision it names. It is no word of a read's end: a window
                // that waits for one reads the board's events alone.
                if (answer != null) {
                    shown = next.get().board();
                    working = answer.working();
                    if (works.send(emitter, follow.work(shown, working))) {
                        lastSent = Instant.now();
                    }
                    // The board decides which issues an open analysis names as not analyzed.
                    if (openAnalyses(emitter, analysisFrames, name)) {
                        lastSent = Instant.now();
                    }
                }
                // A Reload's read that ended is told, however quickly it ran; any other read's
                // only once its progress was told, at its stop.
                boolean ended = !readsNow && (owed || ends.whole() != told.whole());
                if (ended && !owed && late) {
                    // The count of the read told at its stop a step ago: it was told then.
                    ended = false;
                    told = ends;
                }
                late = false;
                if (ended) {
                    late = ends.all() == told.all();
                    told = ends;
                    owed = false;
                }
                final boolean readFailed = ended && failed.isPresent();
                if (changed) {
                    lastSent = Instant.now();
                }
                if (readFailed) {
                    // A read that failed after the first board: its problem, and the stream stays;
                    // told after a change that arrived in the same step, never instead of it.
                    emitter.send(
                            SseEmitter.event()
                                    .name("load")
                                    .data(
                                            failure(failed.get().cause()),
                                            MediaType.APPLICATION_JSON));
                    lastSent = Instant.now();
                } else if (changed || (ended && boardBefore)) {
                    // The change was this step's word, or the last step's board told the read's
                    // end; no progress, end or keep-alive follows it.
                } else if (readsNow) {
                    load(emitter, follow, Instant.now());
                    lastSent = Instant.now();
                    if (!owed) {
                        told = new ChangesRegistry.ReadEnds(ends.all(), told.whole());
                    }
                    owed = true;
                } else if (ended) {
                    // A read that changed nothing sends no board; the window is told it ended.
                    emitter.send(
                            SseEmitter.event()
                                    .name("load")
                                    .data(Map.of("state", "done"), MediaType.APPLICATION_JSON));
                    lastSent = Instant.now();
                } else if (!Instant.now().isBefore(lastSent.plus(keepAlive))) {
                    emitter.send(SseEmitter.event().comment(" keep-alive"));
                    lastSent = Instant.now();
                }
                boardBefore = changed;
            }
        } catch (final IOException | RuntimeException e) {
            // The window went away; its subscription goes with it.
            LOG.debug("A stream ended: {}", LogText.of(e.getMessage()));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            subscription.close();
            ended(emitter);
        }
    }

    /**
     * The reads ended once the read told has been counted, or as they stand after a moment: a read
     * the registry does not count is told by its stop alone.
     */
    private static ChangesRegistry.ReadEnds counted(
            final WorkService.Follow follow, final ChangesRegistry.ReadEnds told)
            throws InterruptedException {
        final long until = System.nanoTime() + COUNTED_WITHIN.toNanos();
        ChangesRegistry.ReadEnds ends = follow.readEnds();
        while (ends.all() == told.all() && System.nanoTime() < until) {
            Thread.sleep(10);
            ends = follow.readEnds();
        }
        return ends;
    }

    /** The held saves a frame tells, the lines {@code GET /projects/{project}/saves} answers. */
    private static java.util.List<org.fuin.porelo.contracts.planner.HeldSave> heldSaves(
            final Changes.Frame frame) {
        return frame.held().stream()
                .filter(org.fuin.porelo.contracts.planner.HeldSave.class::isInstance)
                .map(org.fuin.porelo.contracts.planner.HeldSave.class::cast)
                .toList();
    }

    /** Tells the window that the held saves changed, so it reads their list. */
    private static void saves(final SseEmitter emitter, final int count) throws IOException {
        emitter.send(
                SseEmitter.event()
                        .name("saves")
                        .data(Map.of("count", count), MediaType.APPLICATION_JSON));
    }
}
