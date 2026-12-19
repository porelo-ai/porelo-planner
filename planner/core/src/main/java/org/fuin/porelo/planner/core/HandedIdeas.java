package org.fuin.porelo.planner.core;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.CommandQueue;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.NewIdea;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Recheck;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;

/**
 * Saves an idea a task reported once per report, keyed by the task's name and the report's number:
 * the key is written as pending before the store saves and as done with the story's id after, so
 * neither a report read again nor a planner stopped mid-save makes a second story. The record is
 * free while the store saves. A key a stop left pending is settled by what the queue tells of the
 * save: its story is taken, one never sent is saved, and one the queue cannot tell of is refused.
 */
public final class HandedIdeas {

    /** A report whose idea's save began and has not ended. */
    public static final String PENDING = "PENDING";

    /** A report whose idea is saved as its story. */
    public static final String DONE = "DONE";

    /** A report whose idea reached some repositories but not all. */
    public static final String PARTLY = "PARTLY";

    /** The most done reports kept; a new one drops the oldest. */
    public static final int MOST_DONE = 1000;

    private HandedIdeas() {}

    /**
     * A report whose idea was taken.
     *
     * @param status {@value #PENDING}, {@value #DONE} or {@value #PARTLY}
     * @param story the story's id once done, else null
     * @param pushed the repositories already pushed when partly saved, else empty
     * @param order the record's generation when it was written, the oldest the lowest
     */
    public record Handed(String status, @Nullable String story, List<String> pushed, long order) {

        /** Copies the repositories. */
        public Handed {
            pushed = List.copyOf(pushed);
        }
    }

    /**
     * The key of a report: the task's container name and the report's number.
     *
     * @param container the task's container name
     * @param seq the report's number, 1 or more
     * @return {@code <container>#<seq>}
     * @throws IllegalArgumentException when the name is no task's name or the number is below 1
     */
    public static String key(final String container, final long seq) {
        Ids.task(container);
        if (seq < 1) {
            throw new IllegalArgumentException("A report's number is 1 or more");
        }
        return container + "#" + seq;
    }

    /**
     * Whether a key is a discussion's offer, the key ideas were kept under before they were taken
     * from reports: a canonical lowercase UUID.
     *
     * @param key the key
     * @return whether it is one
     */
    public static boolean offerKey(final String key) {
        try {
            return UUID.fromString(key).toString().equals(key);
        } catch (final IllegalArgumentException notOne) {
            return false;
        }
    }

    /** Whether a text is a report's number as {@link #key} writes it: 1 up to a long's most. */
    private static boolean isNumber(final String text) {
        if (!text.matches("[1-9][0-9]{0,18}")) {
            return false;
        }
        try {
            Long.parseLong(text);
            return true;
        } catch (final NumberFormatException overflow) {
            return false;
        }
    }

    /** Whether an id may be a new story's, as {@link #validate} takes it. */
    private static boolean isStory(final String id) {
        return Ids.isReference(id) || id.matches("ST[1-9][0-9]{0,4}");
    }

    /**
     * Checks a report's idea as the record keeps it.
     *
     * @param key the report's key
     * @param handed what the record keeps of it
     * @throws IllegalArgumentException when a part fails its check
     */
    public static void validate(final String key, final Handed handed) {
        final int hash = key.lastIndexOf('#');
        if (hash < 0
                || !Ids.isTask(key.substring(0, hash))
                || !isNumber(key.substring(hash + 1))
                || handed.order() < 0) {
            throw new IllegalArgumentException("a handed idea fails its check");
        }
        final String story = handed.story();
        switch (handed.status()) {
            case DONE -> {
                // A tracker answers the new story's reference, the mock board an ST number.
                if (story == null || !isStory(story)) {
                    throw new IllegalArgumentException("a handed idea fails its check");
                }
                Ids.story(story);
            }
            case PENDING, PARTLY -> {
                if (story != null) {
                    throw new IllegalArgumentException("a handed idea fails its check");
                }
            }
            default -> throw new IllegalArgumentException("a handed idea fails its check");
        }
        handed.pushed().forEach(Ids::name);
    }

    /**
     * Saves a report's idea, the record's lock held to note its begin and its end alone. One caller
     * at a time: a key found pending is one a stop left, never one being saved now.
     *
     * @param store the project's store
     * @param queue the project's command queue, which writes the idea
     * @param record the work record, not locked
     * @param key the report's key, checked
     * @param idea the idea
     * @param shape the faults of the idea's shape its reader found
     * @param taken what else the write that records the saved story changes, so the report is taken
     *     in the same write
     * @return the story's id
     * @throws WorkRefusal {@code IdeaRefused} for an idea its check refuses, or a report whose save
     *     is partly pushed, or pending with nothing the queue can tell of it; others as the record
     *     or the store refuse
     */
    static String save(
            final PlanningStore store,
            final CommandQueue queue,
            final WorkRun.Record record,
            final String key,
            final NewIdeas.Idea idea,
            final List<String> shape,
            final java.util.function.UnaryOperator<Snapshot> taken) {
        final Handed noted = record.latest().ideas().get(key);
        if (noted == null || PENDING.equals(noted.status())) {
            // A board not read yet is read whole here, where no other save waits for it.
            store.board();
        }
        final Begun begun =
                record.locked(session -> begin(store, queue, session, key, idea, shape, taken));
        if (begun instanceof Stands stands) {
            return stands.story();
        }
        final Due due = (Due) begun;
        // An idea changes no item held, so no other save refuses it and no board is read whole;
        // its own check runs once more where the store saves it.
        // The command's id is the group's own, so an idea held in the outbox never blocks a later
        // idea's save under the same id.
        final String group = group(key, due.pending());
        final Command.CreateIdea create =
                new Command.CreateIdea(
                        group + "/0",
                        due.idea(),
                        Basis.none(),
                        new Recheck(
                                Set.of(),
                                Set.of(),
                                dependencies -> NewIdeas.check(dependencies.board(), idea, shape)));
        // A queue that fails to answer may have written the idea: the report stays pending, and
        // the next read asks the queue what became of it.
        final CommandOutcome outcome = queue.submit(new CommandGroup(group, List.of(create)));
        if (outcome instanceof CommandOutcome.Done done) {
            final String story = Objects.requireNonNull(done.created().get(create.id())).item();
            ended(record, key, due.pending(), now -> taken.apply(done(now, key, story)));
            return story;
        }
        final Throwable refused;
        final boolean unwritten;
        if (outcome instanceof CommandOutcome.Refused refusal) {
            refused = refusal.cause();
            // The idea's own check runs where the store saves it, before anything is written.
            unwritten = !refusal.mayHaveWritten() || refused instanceof WorkRefusal;
        } else {
            // A held group stays for the owner account to resend, so its report stays pending and
            // a report read again never makes the idea a second time.
            refused = new StoreException.Busy("");
            unwritten = false;
        }
        if (refused instanceof StoreException.PartlySaved partly) {
            ended(
                    record,
                    key,
                    due.pending(),
                    now -> with(now, key, new Handed(PARTLY, null, partly.pushed(), next(now))));
        } else if (unwritten) {
            ended(record, key, due.pending(), now -> without(now, key));
        }
        // A refusal that may have written keeps the report pending, so no read again makes a
        // second idea.
        throw SaveOutcomes.passedOn(refused);
    }

    /** What the record's first step found of a report's idea. */
    private sealed interface Begun {}

    /** Its story stands. */
    private record Stands(String story) implements Begun {}

    /** It is noted as pending and to be saved now. */
    private record Due(NewIdea idea, Handed pending) implements Begun {}

    /**
     * Notes the save's begin under the lock, or answers the story that stands: a key a stop left
     * pending is settled first.
     */
    private static Begun begin(
            final PlanningStore store,
            final CommandQueue queue,
            final WorkRun.Session session,
            final String key,
            final NewIdeas.Idea idea,
            final List<String> shape,
            final java.util.function.UnaryOperator<Snapshot> taken) {
        Snapshot snapshot = session.read();
        final Handed known = snapshot.ideas().get(key);
        if (known != null) {
            if (!PENDING.equals(known.status())) {
                return new Stands(known(known));
            }
            final String before = group(key, known);
            switch (queue.known(before)) {
                case CommandQueue.Known.Written written
                        when !written.items().isEmpty() && isStory(written.items().getFirst()) -> {
                    final String story = written.items().getFirst();
                    session.write(taken.apply(done(snapshot, key, story)));
                    return new Stands(story);
                }
                case CommandQueue.Known.NeverTaken _ -> {
                    snapshot = without(snapshot, key);
                    session.write(snapshot);
                }
                default -> {
                    // Refused before the stop with nothing written: it is saved as if never sent.
                    if (!queue.letGo(before)) {
                        known(known);
                    }
                    snapshot = without(snapshot, key);
                    session.write(snapshot);
                }
            }
        }
        // The board held, read where no other writer of the record can begin a run beside it.
        final Board board = store.board();
        final NewIdea checked = NewIdeas.check(board, idea, shape);
        final Handed noted = new Handed(PENDING, null, List.of(), next(snapshot));
        // A run whose story is gone would be taken over by a new story saved under its ID; it goes
        // in the same write that records the save as pending, so no stop between them keeps it.
        final Snapshot pending = with(RunSaves.withoutGoneRuns(snapshot, board), key, noted);
        session.preflight(pending);
        session.write(pending);
        return new Due(checked, noted);
    }

    /** Notes a save's end on the record as it stands then, unless the key is another's by now. */
    private static void ended(
            final WorkRun.Record record,
            final String key,
            final Handed pending,
            final java.util.function.UnaryOperator<Snapshot> change) {
        record.locked(
                session -> {
                    final Snapshot now = session.read();
                    if (pending.equals(now.ideas().get(key))) {
                        session.write(change.apply(now));
                    }
                    return Boolean.TRUE;
                });
    }

    private static Snapshot done(final Snapshot snapshot, final String key, final String story) {
        return with(snapshot, key, new Handed(DONE, story, List.of(), next(snapshot)));
    }

    /**
     * The id of the save of a pending report: drawn from its key and the note's own number, so the
     * record alone names it after a stop, and a save begun anew never meets the one before it.
     */
    private static String group(final String key, final Handed pending) {
        return UUID.nameUUIDFromBytes(
                        (key + "/" + pending.order())
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
    }

    private static String known(final Handed known) {
        final String story = known.story();
        if (DONE.equals(known.status()) && story != null) {
            return story;
        }
        final String reason =
                PARTLY.equals(known.status())
                        ? "The idea of this report was saved only in part and is not saved again."
                        : "The save of this report's idea did not end and is not made again.";
        throw WorkRefusal.ideaRefused(reason, List.of("report: " + reason), known.pushed());
    }

    private static long next(final Snapshot snapshot) {
        return snapshot.generation() + 1;
    }

    private static Snapshot with(final Snapshot snapshot, final String key, final Handed handed) {
        final Map<String, Handed> ideas = new LinkedHashMap<>(snapshot.ideas());
        ideas.put(key, handed);
        while (ideas.values().stream().filter(h -> DONE.equals(h.status())).count() > MOST_DONE) {
            ideas.entrySet().stream()
                    .filter(entry -> DONE.equals(entry.getValue().status()))
                    .min(Comparator.comparingLong(entry -> entry.getValue().order()))
                    .map(Map.Entry::getKey)
                    .ifPresent(ideas::remove);
        }
        return snapshot.withIdeas(next(snapshot), ideas);
    }

    private static Snapshot without(final Snapshot snapshot, final String key) {
        final Map<String, Handed> ideas = new LinkedHashMap<>(snapshot.ideas());
        ideas.remove(key);
        return snapshot.withIdeas(next(snapshot), ideas);
    }
}
