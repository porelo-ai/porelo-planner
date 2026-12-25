package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.store.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The keys callers gave their saves in one project, each with the answer its first call got, so a
 * call sent again after a lost answer gets that answer and writes nothing.
 *
 * <p>A key is kept before anything of its call is judged or sent, and names each group the call
 * hands to the queue before that group is taken. So after a stop of the planner a key without a
 * group is known to have sent nothing, and one with a group is never taken for free. Beside the
 * newest {@link #MOST} answered keys it remembers which keys and saves it kept once, so it can tell
 * a save that left from one that never came.
 */
final class KeptKeys {

    /** The most answered keys kept. */
    static final int MOST = CommandOutbox.MOST_WRITTEN;

    /** The most keys and saves remembered after they left. */
    static final int MOST_GONE = 20_000;

    /** The most bytes one key's file holds: the answer of a large board change fits. */
    private static final int MOST_BYTES = 4 * 1024 * 1024;

    /**
     * How long after a late begin an unknown name may still be one given out before: a caller asks
     * about its save within hours.
     */
    private static final Duration UNSURE = Duration.ofDays(1);

    /** The files' JSON, held as strict as the planner's other records. */
    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                    .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .build();

    private static final Pattern FILE = Pattern.compile("key-[0-9a-f]{64}\\.json");

    private static final Logger LOG = LoggerFactory.getLogger(KeptKeys.class);

    /**
     * One key as kept.
     *
     * @param format the file's form
     * @param project the project
     * @param key the caller's key
     * @param caller the task that gave it, empty for the window
     * @param print the digest of the call's operation and content
     * @param at when it was taken, in UTC
     * @param groups the groups its call handed to the queue, in order
     * @param status the HTTP status answered, 0 while none was
     * @param type the answer's content type, empty for none
     * @param body the answer's body
     */
    record Kept(
            int format,
            String project,
            String key,
            String caller,
            String print,
            Instant at,
            List<String> groups,
            int status,
            String type,
            String body) {

        /** Copies the groups. */
        Kept {
            groups = List.copyOf(groups);
        }

        boolean answered() {
            return status != 0;
        }
    }

    /**
     * What left, by the first 16 hex digits of each name's digest, the oldest first.
     *
     * @param format the file's form
     * @param since when the remembering began
     * @param late whether saves were taken in the project before it began
     * @param full whether some of those that left are no longer remembered
     * @param names the names
     */
    record Gone(int format, Instant since, boolean late, boolean full, List<String> names) {

        /** Copies the names. */
        Gone {
            names = List.copyOf(names);
        }
    }

    /** What became of a key asked for. */
    sealed interface Taken {

        /** The key was free: the call goes on and ends it. */
        record Free(Call call) implements Taken {}

        /** The same call still runs; completed when it ended. */
        record Running(CompletableFuture<Void> ended) implements Taken {}

        /** The same call was answered. */
        record Answered(Kept kept) implements Taken {}

        /** The key was given with other content or by another caller. */
        record Reused() implements Taken {}

        /** The same key was kept once and has left; what its call did is not known any more. */
        record Left() implements Taken {}

        /** The planner stopped, or could not keep the answer, after something was sent. */
        record Untold(Kept kept) implements Taken {}
    }

    /** What is known of a name no save or key is kept under. */
    enum Absent {
        /** It surely never came. */
        NEVER,
        /** It was kept once. */
        LEFT,
        /** The planner cannot tell. */
        UNKNOWN
    }

    private final String project;

    private final Clock clock;

    /** Where the files lie, or null when the keys are kept in memory alone. */
    private final @Nullable Path directory;

    private final @Nullable DurableFile files;

    /** The keys, those of one moment in the order they were taken. */
    private final Map<String, Kept> keys = new LinkedHashMap<>();

    private final Map<String, CompletableFuture<Void>> running = new HashMap<>();

    private final LinkedHashSet<String> gone = new LinkedHashSet<>();

    private Gone remembered;

    /**
     * Saves told as left and not yet remembered. Whoever tells them holds the outbox's monitor,
     * while a call that ends asks the outbox under this one's: so they are only noted here.
     */
    private final java.util.concurrent.ConcurrentLinkedQueue<String> leaving =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** Whether the project's saves stopped: what another opened since is never written over. */
    private boolean closed;

    private KeptKeys(
            final String project,
            final Clock clock,
            final @Nullable Path directory,
            final @Nullable DurableFile files,
            final Gone remembered) {
        this.project = project;
        this.clock = clock;
        this.directory = directory;
        this.files = files;
        this.remembered = remembered;
    }

    /**
     * Keeps the keys in memory, until the planner stops.
     *
     * @param project the project
     * @param clock when a key is taken
     * @return the keys
     */
    static KeptKeys inMemory(final String project, final Clock clock) {
        return new KeptKeys(
                project, clock, null, null, new Gone(1, clock.instant(), true, false, List.of()));
    }

    /**
     * Opens the keys kept beside a project's outbox.
     *
     * @param project the project
     * @param directory the project's own state directory
     * @param files the durable files
     * @param clock when a key is taken
     * @param late whether the project has an outbox from before, whose saves left unremembered
     * @return the keys
     * @throws WorkRefusal when a file cannot be read: a key must never pass for free
     */
    static KeptKeys opened(
            final String project,
            final Path directory,
            final DurableFile files,
            final Clock clock,
            final boolean late) {
        final KeptKeys opened =
                new KeptKeys(
                        project,
                        clock,
                        directory,
                        files,
                        new Gone(1, clock.instant(), late, false, List.of()));
        try {
            opened.read(directory, files);
        } catch (final IOException | RuntimeException failed) {
            throw opened.unavailable("cannot be read", failed);
        }
        return opened;
    }

    private void read(final Path from, final DurableFile durable) throws IOException {
        final Path left = from.resolve("keys-gone.json");
        durable.removeLeftovers(left);
        final byte[] known = durable.read(left, MOST_BYTES);
        if (known == null) {
            durable.write(left, bytes(remembered));
        } else {
            remembered = JSON.readValue(known, Gone.class);
            if (remembered.format() != 1) {
                throw new IllegalArgumentException("a form this planner does not know");
            }
            gone.addAll(remembered.names());
        }
        final List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> each = Files.newDirectoryStream(from, "key-*.json")) {
            each.forEach(found::add);
        }
        for (final Path file : found) {
            if (!FILE.matcher(file.getFileName().toString()).matches()) {
                continue;
            }
            final byte[] bytes = durable.read(file, MOST_BYTES);
            if (bytes == null) {
                continue;
            }
            final Kept kept = JSON.readValue(bytes, Kept.class);
            if (kept.format() != 1
                    || !kept.project().equals(project)
                    || !file.equals(file(from, kept.key()))) {
                throw new IllegalArgumentException("a key's file that is not its own");
            }
            keys.put(kept.key(), kept);
        }
    }

    /**
     * Takes a key for a call, before anything of it is judged.
     *
     * @param key the key
     * @param caller the task that gave it, empty for the window
     * @param print the digest of the call's operation and content
     * @return the key taken, or what became of it before
     * @throws WorkRefusal when the key cannot be kept: then nothing may be sent
     */
    synchronized Taken take(final String key, final String caller, final String print) {
        final @Nullable Kept known = keys.get(key);
        if (known != null) {
            if (!known.caller().equals(caller) || !known.print().equals(print)) {
                return new Taken.Reused();
            }
            final @Nullable CompletableFuture<Void> call = running.get(key);
            if (call != null) {
                return new Taken.Running(call);
            }
            if (known.answered()) {
                return new Taken.Answered(known);
            }
            if (!known.groups().isEmpty()) {
                return new Taken.Untold(known);
            }
            // Stopped before any group was handed on: nothing was sent, so the call is made now.
        } else if (gone.contains(digest(key).substring(0, 16))) {
            return new Taken.Left();
        }
        keep(new Kept(1, project, key, caller, print, clock.instant(), List.of(), 0, "", ""));
        running.put(key, new CompletableFuture<>());
        return new Taken.Free(new Call(key));
    }

    /** Stands among a key's groups where the call's answer tells how a part of it ended. */
    static final String ANSWER = "answer";

    /** A key's running call. */
    final class Call {

        private final String key;

        private boolean stands;

        private Call(final String key) {
            this.key = key;
        }

        /**
         * Names a group the call hands to the queue, kept before the queue takes it.
         *
         * @param group the group's id
         * @throws WorkRefusal when it cannot be kept: then the group must not be sent
         */
        void hands(final String group) {
            synchronized (KeptKeys.this) {
                final Kept now = kept();
                final List<String> groups = new ArrayList<>(now.groups());
                groups.add(group);
                keep(with(now, groups, 0, "", ""));
            }
        }

        /**
         * Lets a refused group go that the queue forgot and the call judges again: its next try, or
         * its answer, tells how the call ended.
         *
         * @param group the group's id
         */
        void judgesAgain(final String group) {
            synchronized (KeptKeys.this) {
                final Kept now = kept();
                final List<String> groups = new ArrayList<>(now.groups());
                if (groups.remove(group)) {
                    keep(with(now, groups, 0, "", ""));
                }
            }
        }

        /**
         * Lets the answer tell how a part of the call ended that no group tells: a move through
         * stages, or a group refused as changed beside others of the call.
         */
        void answerTells() {
            synchronized (KeptKeys.this) {
                if (!kept().groups().contains(ANSWER)) {
                    hands(ANSWER);
                }
            }
        }

        /**
         * Names one save in place of the groups the call wrote it in, as the stages of a move are,
         * so the key tells what that save tells.
         *
         * @param save the save's id
         */
        void wroteAs(final String save) {
            synchronized (KeptKeys.this) {
                keep(with(kept(), List.of(save), 0, "", ""));
            }
        }

        /** Says that something the call handed on is written, or may be. */
        void wrote() {
            synchronized (KeptKeys.this) {
                stands = true;
            }
        }

        /**
         * Ends the call with its answer. A refusal of which nothing is written or held frees the
         * key, so the same call may be made again once its cause is gone.
         *
         * @param status the HTTP status
         * @param type the content type, empty for none
         * @param body the body
         * @param held whether a group is still kept by the queue, or kept as written
         */
        void ends(
                final int status,
                final String type,
                final String body,
                final Predicate<String> held) {
            synchronized (KeptKeys.this) {
                try {
                    final Kept now = kept();
                    if (status >= 400 && !stands && now.groups().stream().noneMatch(held)) {
                        remove(key);
                    } else {
                        keep(with(now, now.groups(), status, type, body));
                        trim();
                    }
                } catch (final RuntimeException unkept) {
                    // The answer still goes out. The key stays taken with its groups, so a repeat
                    // is told to look the save up and writes nothing.
                    LOG.warn(
                            "The answer of a keyed save of project {} could not be kept: {}",
                            LogText.of(project),
                            LogText.of(String.valueOf(unkept.getMessage())));
                } finally {
                    final CompletableFuture<Void> ended = running.remove(key);
                    if (ended != null) {
                        ended.complete(null);
                    }
                }
            }
        }

        private Kept kept() {
            return java.util.Objects.requireNonNull(keys.get(key), "the key of a running call");
        }
    }

    /**
     * The key as kept.
     *
     * @param key the key
     * @return the key, or empty when it is not kept
     */
    synchronized Optional<Kept> kept(final String key) {
        return Optional.ofNullable(keys.get(key));
    }

    /**
     * Tells whether a key's call still runs.
     *
     * @param key the key
     * @return true while it runs
     */
    synchronized boolean runs(final String key) {
        return running.containsKey(key);
    }

    /**
     * Notes saves that are no longer kept, so each is told from one that never came. They are
     * remembered on a thread of their own, so whoever lets them go waits for neither this record's
     * monitor nor its file.
     *
     * @param names their ids
     */
    void left(final List<String> names) {
        if (leaving.addAll(names)) {
            Thread.ofVirtual().name("planner-saves-left").start(this::remember);
        }
    }

    /** Remembers the saves noted as left; one that cannot be written down is kept in memory. */
    synchronized void remember() {
        final List<String> names = new ArrayList<>();
        for (String name = leaving.poll(); name != null; name = leaving.poll()) {
            names.add(name);
        }
        if (names.isEmpty()) {
            return;
        }
        try {
            remember(names);
        } catch (final WorkRefusal unkept) {
            // Logged where it was thrown; only a later question about the save is told less.
            LOG.debug("The saves that left are remembered in memory alone", unkept);
        }
    }

    /**
     * Writes nothing more: another may open the same files now. What a call still running hands on
     * is refused, and its key stays as the files hold it.
     */
    synchronized void close() {
        remember();
        closed = true;
    }

    private void remember(final List<String> names) {
        names.forEach(name -> gone.add(digest(name).substring(0, 16)));
        boolean full = remembered.full();
        while (gone.size() > MOST_GONE) {
            gone.remove(gone.iterator().next());
            full = true;
        }
        remembered = new Gone(1, remembered.since(), remembered.late(), full, List.copyOf(gone));
        if (directory != null && files != null && !closed) {
            try {
                files.write(directory.resolve("keys-gone.json"), bytes(remembered));
            } catch (final IOException unkept) {
                throw unavailable("cannot be written", unkept);
            }
        }
    }

    /**
     * Tells what is known of a name nothing is kept under.
     *
     * @param name a save's id or a key
     * @return what is known
     */
    synchronized Absent absent(final String name) {
        remember();
        if (gone.contains(digest(name).substring(0, 16))) {
            return Absent.LEFT;
        }
        final boolean early =
                remembered.late() && clock.instant().isBefore(remembered.since().plus(UNSURE));
        return remembered.full() || early ? Absent.UNKNOWN : Absent.NEVER;
    }

    /** Lets the oldest ended keys go over the most kept, remembered before they are removed. */
    private void trim() {
        final List<Kept> ended =
                keys.values().stream()
                        .filter(each -> each.answered() || !running.containsKey(each.key()))
                        .sorted(Comparator.comparing(Kept::at))
                        .toList();
        if (ended.size() <= MOST) {
            return;
        }
        final List<String> over =
                ended.subList(0, ended.size() - MOST).stream().map(Kept::key).toList();
        remember(over);
        over.forEach(this::remove);
    }

    private static Kept with(
            final Kept now,
            final List<String> groups,
            final int status,
            final String type,
            final String body) {
        return new Kept(
                now.format(),
                now.project(),
                now.key(),
                now.caller(),
                now.print(),
                now.at(),
                groups,
                status,
                type,
                body);
    }

    private void keep(final Kept kept) {
        if (closed) {
            throw unavailable("are closed", new IllegalStateException("the planner stops"));
        }
        if (directory != null && files != null) {
            try {
                final Path file = file(directory, kept.key());
                final byte[] bytes = bytes(kept);
                if (bytes.length > MOST_BYTES) {
                    // It could not be read at the next start, which would keep the project shut.
                    throw new DurableFile.TooLarge(file, MOST_BYTES);
                }
                files.write(file, bytes, () -> keys.put(kept.key(), kept));
            } catch (final IOException unkept) {
                throw unavailable("cannot be written", unkept);
            }
        } else {
            keys.put(kept.key(), kept);
        }
    }

    private void remove(final String key) {
        if (directory != null && !closed) {
            try {
                Files.deleteIfExists(file(directory, key));
            } catch (final IOException unkept) {
                throw unavailable("cannot be written", unkept);
            }
        }
        keys.remove(key);
    }

    private static Path file(final Path directory, final String key) {
        return directory.resolve("key-" + digest(key) + ".json");
    }

    private static byte[] bytes(final Object document) {
        return JSON.writeValueAsString(document).getBytes(StandardCharsets.UTF_8);
    }

    private WorkRefusal unavailable(final String what, final Exception failed) {
        final String why = "The saves' keys " + what + ": " + failed.getClass().getSimpleName();
        LOG.warn(
                "The saves' keys of project {} {}: {}",
                LogText.of(project),
                what,
                LogText.of(String.valueOf(failed.getMessage())));
        // Taken or named before its group goes on; KeyedSaves says when an earlier one stands.
        return WorkRefusal.savesUnavailable(project, why, true);
    }

    /**
     * The SHA-256 of a text, in hex.
     *
     * @param text the text
     * @return the digest
     */
    static String digest(final String text) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The names of the keys kept, for a test of what stays. */
    synchronized Set<String> names() {
        return Set.copyOf(keys.keySet());
    }
}
