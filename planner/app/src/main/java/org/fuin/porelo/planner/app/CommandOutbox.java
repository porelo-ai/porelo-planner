package org.fuin.porelo.planner.app;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Reason;
import org.fuin.porelo.planner.core.plan.SaveMoves;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.ForgeAnswer;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One project's commands on disk, in the planner's state directory beside the work record: every
 * group a save makes is written here before its first call to the store, and every change of a
 * command's state is written before the call it concerns. The file keeps no rule: per command it
 * keeps the versions the command was judged on, of its target and of every item it read, and the
 * command's changes as data.
 *
 * <p>At open, a command the planner stopped in the middle of is settled against a fresh read of the
 * items it names, never against a board copy taken before the stop: the board showing every part it
 * writes means done, its target still at the version judged means queued again, anything else holds
 * it for the owner account. A command whose parts the board cannot show is held, never told done
 * and never sent twice. A file of another repository or branch is never run again: its open
 * commands are kept held under that source.
 *
 * <p>Every try of a group that ends refused or held is kept on the command it ended at, with its
 * time and reason, until the group leaves the file.
 */
final class CommandOutbox implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CommandOutbox.class);

    /** The file's name in the project's state directory. */
    static final String FILE = "outbox.json";

    /**
     * The form of the file this planner writes; a file of form 1 reads with no tries, one of form 2
     * with no forge's answer on its tries, one of form 3 or earlier with no caller on its commands,
     * one of form 4 or earlier with no record due, one of form 5 or earlier with no command waiting
     * for the tracker, one of form 6 or earlier with no plan's events due, one of form 7 or earlier
     * with no window on its commands and no group kept written, one of form 8 or earlier with no
     * begin and no untold mark on its tries, one of form 9 or earlier with no note on a group kept
     * written.
     */
    static final int FORMAT = 10;

    /** The fixed id a Labels correction's command once had, before each had one of its own. */
    static final String LEGACY_LABELS_ID = "labels";

    /** The kind of a Labels correction's command in the file. */
    static final String LABELS_KIND = "labels";

    /** The most bytes the file holds. */
    static final int MOST = WorkRecord.MOST_RECORD;

    /** The room a queued group leaves free, so starting, ending and holding a command fit. */
    static final int RESERVE = 1024 * 1024;

    /**
     * The most tries a command keeps, its newest, so resends of one refused save, each with the
     * forge's answer, never use up the reserve.
     */
    static final int MOST_TRIES = 100;

    /** The most groups written whole the file keeps, the newest. */
    static final int MOST_WRITTEN = 1000;

    /** The most characters a reason's subject holds. */
    static final int MOST_SUBJECT = 256;

    /** The wait of a command that may be sent at once: none, as any time before now. */
    static final Instant NOW = Instant.EPOCH;

    /** The kinds a reason is named by: the store's refusals and a failure that is none of them. */
    static final Set<String> REASONS =
            Set.of(
                    "NoSuchStory",
                    "NoSuchIssue",
                    "WorkflowMissing",
                    "CredentialRefused",
                    "NoForgeAccess",
                    "VaultLocked",
                    "Unreachable",
                    "Unreadable",
                    "ItemsDirectoryRefused",
                    "StaleRevision",
                    "Changed",
                    "BasisIncomplete",
                    "NotSavable",
                    "InStory",
                    "Busy",
                    "PartlySaved",
                    "LabelsNotKept",
                    "NotOffered");

    /** Where a command stands. */
    enum State {
        /** Waiting for the commands before it. */
        QUEUED,
        /** Its call to the store began and has not ended. */
        IN_FLIGHT,
        /** Written. */
        DONE,
        /** Refused by the store before it wrote anything. */
        REFUSED,
        /** Held for the owner account: it may stand in part, or it waits behind one that does. */
        HELD
    }

    /**
     * The repository and branch a file's commands are written to.
     *
     * @param repository the project's repository
     * @param branch the branch, empty for none
     */
    record Source(String repository, String branch) {}

    /**
     * Why a command is refused or held, in the store's refusal kinds and their bounded words.
     *
     * @param name the kind, empty for none
     * @param subject what it is about
     * @param right the right a forge named as missing, empty for none
     * @param places the places of a conflict, by their fixed names; empty for any other reason
     */
    record Why(String name, String subject, String right, List<String> places) {

        static final Why NONE = new Why("", "", "");

        /** Copies the places. */
        Why {
            places = List.copyOf(places);
        }

        /** A reason without places. */
        Why(final String name, final String subject, final String right) {
            this(name, subject, right, List.of());
        }

        /**
         * Keeps a store's refusal as it can be told again; any other failure, a fault of the
         * planner's own among them, as NotOffered. A rate limit is kept as the Unreachable it is,
         * the kind the window knows.
         */
        static Why of(final Throwable cause) {
            final Why why =
                    cause instanceof StoreException refusal
                                    && !(refusal instanceof StoreException.Fault)
                            ? new Why(
                                    refusal instanceof StoreException.Unreachable
                                            ? "Unreachable"
                                            : refusal.getClass().getSimpleName(),
                                    refusal.subject(),
                                    refusal instanceof StoreException.NoForgeAccess access
                                                    && access.right() != null
                                            ? access.right()
                                            : "")
                            : new Why("NotOffered", "", "");
            return why.sound() ? why : new Why(why.name(), "", "");
        }

        /** Whether it is one the file may keep: a known kind with bounded, shown words. */
        boolean sound() {
            if (!REASONS.contains(name)
                    || !places.isEmpty() && !name.equals("Changed")
                    || places.size() > Written.Conflict.MOST
                    || places.stream().anyMatch(p -> !Written.Conflict.PLACE.matcher(p).matches())
                    || subject.codePointCount(0, subject.length()) > MOST_SUBJECT
                    || subject.codePoints().anyMatch(Writes.Reason::unshown)) {
                return false;
            }
            if (name.equals("NoForgeAccess")) {
                try {
                    return new StoreException.NoForgeAccess(subject, right.isEmpty() ? null : right)
                            .subject()
                            .equals(subject);
                } catch (final IllegalArgumentException refused) {
                    return false;
                }
            }
            return right.isEmpty();
        }

        /** The refusal as a run keeps it. */
        SaveFailure failure() {
            return new SaveFailure(name, subject, List.of(), right.isEmpty() ? null : right);
        }
    }

    /**
     * One try of a group, kept on the command it ended at.
     *
     * @param at when it ended, in UTC
     * @param result how it ended: refused or held; a group written whole leaves the file, so no try
     *     is kept done
     * @param why why it was refused or held
     * @param answer the forge's own answer that refused it, {@link Answer#NONE} when it gave none
     * @param begun when its write began, in UTC; {@link #NOW} when not known, as for a try ended at
     *     an open after a stop or one kept by a form before begins were kept
     * @param untold whether the tracker did not tell whether its write stands: held for an outcome
     *     not known, never for a part the tracker told written
     */
    record Try(Instant at, State result, Why why, Answer answer, Instant begun, boolean untold) {

        /** A try of a told outcome whose begin is not kept. */
        Try(final Instant at, final State result, final Why why, final Answer answer) {
            this(at, result, why, answer, NOW, false);
        }

        /**
         * Whether it is one the file may keep: refused or held, with a sound reason and answer,
         * begun not after it ended, and untold only when held.
         */
        boolean sound() {
            return (result == State.REFUSED || result == State.HELD)
                    && why.sound()
                    && answer.sound()
                    && !begun.isAfter(at)
                    && (!untold || result == State.HELD);
        }

        /** Whether its begin is known. */
        boolean begins() {
            return !begun.equals(NOW);
        }
    }

    /**
     * A forge's own answer as the file keeps it, its words cleaned as {@link ForgeAnswer} cleans
     * them.
     *
     * @param status the HTTP status, 0 for none
     * @param text the forge's words, cleaned
     * @param requestId the forge's id of the request, empty for none
     */
    record Answer(int status, String text, String requestId) {

        /** No answer. */
        static final Answer NONE = new Answer(0, "", "");

        /** The forge's answer a store's refusal keeps, or none. */
        static Answer of(final Throwable cause) {
            if (cause instanceof StoreException refusal && refusal.answer().isPresent()) {
                final ForgeAnswer answer = refusal.answer().get();
                final String id = answer.requestId();
                return new Answer(answer.status(), answer.text(), id == null ? "" : id);
            }
            return NONE;
        }

        /** Whether it is none, or an answer as {@link ForgeAnswer} would give it. */
        boolean sound() {
            if (equals(NONE)) {
                return true;
            }
            try {
                new ForgeAnswer(status, text, requestId.isEmpty() ? null : requestId);
                return true;
            } catch (final IllegalArgumentException unsound) {
                return false;
            }
        }
    }

    /**
     * A new issue as data, its unset values left out.
     *
     * @param repository the repository
     * @param title the title
     * @param mustBeTrue what must be true
     * @param worker who works it
     * @param labels its topic labels
     * @param set the values given: size, estimate, task, priority, story, state, and each other
     *     part by {@code part } and its name
     */
    record IssueData(
            String repository,
            String title,
            String mustBeTrue,
            String worker,
            List<String> labels,
            Map<String, String> set) {}

    /**
     * A label call as data, its unset values left out.
     *
     * @param action the action
     * @param label the label
     * @param set the values given: color, description
     */
    record CallData(String action, String label, Map<String, String> set) {}

    /**
     * What a section's heading is kept after in {@link Changes#parts}, in the order the edit names
     * them; a removed section has an empty text, which an edit never writes.
     */
    static final String SECTION = "section:";

    /** A section's optional new heading in the text command's named values. */
    static final String AS = "as:";

    /**
     * A paragraph's ordinal key: its target is a value, so a long text is never a JSON field name.
     */
    static final String PARAGRAPH = "paragraph:";

    /**
     * A command's changes as data; the command's kind says which members it fills, the others stay
     * empty.
     *
     * @param issueStates a write's issue states
     * @param storyStates a write's story states
     * @param workers a write's workers
     * @param priorities a write's story priorities
     * @param issueReasons a write's issue reasons
     * @param storyReasons a write's story reasons
     * @param values the named values: fields, a text's kind and title, a story's own words; for a
     *     write, the text each issue's {@code Plan} field is set to, by id, empty to clear it
     * @param parts the parts a text writes
     * @param removed the parts a text removes
     * @param labels the labels a text sets, when {@code labelsSet}
     * @param labelsSet whether a text sets labels
     * @param ids the blockers, the story's issues, or the issues a story is made from
     * @param calls the label calls
     * @param text a comment's text
     * @param issues the issues created
     * @param landings where each issue move leaves its tracker's open or closed state, when its new
     *     state alone does not show it; none in a command written before they were kept
     */
    record Changes(
            Map<String, String> issueStates,
            Map<String, String> storyStates,
            Map<String, String> workers,
            Map<String, String> priorities,
            Map<String, Writes.Reason> issueReasons,
            Map<String, Writes.Reason> storyReasons,
            Map<String, String> values,
            Map<String, String> parts,
            List<String> removed,
            List<String> labels,
            boolean labelsSet,
            List<String> ids,
            List<CallData> calls,
            String text,
            List<IssueData> issues,
            Map<String, Writes.Landing> landings) {

        /** Changes that keep no landing. */
        Changes(
                final Map<String, String> issueStates,
                final Map<String, String> storyStates,
                final Map<String, String> workers,
                final Map<String, String> priorities,
                final Map<String, Writes.Reason> issueReasons,
                final Map<String, Writes.Reason> storyReasons,
                final Map<String, String> values,
                final Map<String, String> parts,
                final List<String> removed,
                final List<String> labels,
                final boolean labelsSet,
                final List<String> ids,
                final List<CallData> calls,
                final String text,
                final List<IssueData> issues) {
            this(
                    issueStates,
                    storyStates,
                    workers,
                    priorities,
                    issueReasons,
                    storyReasons,
                    values,
                    parts,
                    removed,
                    labels,
                    labelsSet,
                    ids,
                    calls,
                    text,
                    issues,
                    Map.of());
        }

        static final Changes NONE =
                new Changes(
                        Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                        Map.of(), List.of(), List.of(), false, List.of(), List.of(), "", List.of());
    }

    /**
     * One command in the file.
     *
     * @param group its group's id
     * @param id its own id
     * @param kind its kind
     * @param target the issue, story or repository it writes
     * @param judged the versions it was judged on, by item id
     * @param changes its changes
     * @param state where it stands
     * @param why why it is refused or held; {@link Why#NONE} otherwise
     * @param resumed whether it was begun before and may stand in part, so a later refusal of it
     *     holds it instead of telling it unwritten
     * @param story the story whose run saves its group, empty for a window's save; a run's group is
     *     repaired by its run, never sent again by the owner account
     * @param caller the task whose call made its group, empty for the window's; a group resumed
     *     after a restart still names it on what it changes
     * @param tries the tries of its group that ended at it, oldest first
     * @param notBefore when a command waiting for the tracker's wait may be sent again, in UTC;
     *     {@link #NOW} for one that may be sent at once
     * @param plan the plan's events of its moves, kept when it was begun, {@link PlanDue#NONE} for
     *     a command none of whose moves the plan tells
     * @param window the window whose save queued its group, empty for an agent's or a run's
     * @param behind the earlier groups of the same window, pending when its group was queued, that
     *     write one of its group's items, in the order taken: its group is judged on the versions
     *     they left of those items
     */
    record Entry(
            String group,
            String id,
            String kind,
            String target,
            Map<String, String> judged,
            Changes changes,
            State state,
            Why why,
            boolean resumed,
            String story,
            String caller,
            List<Try> tries,
            Instant notBefore,
            PlanDue plan,
            String window,
            List<String> behind) {

        /** Copies the tries, keeping the newest {@link #MOST_TRIES} of a longer list. */
        Entry {
            tries =
                    List.copyOf(
                            tries.size() > MOST_TRIES
                                    ? tries.subList(tries.size() - MOST_TRIES, tries.size())
                                    : tries);
            behind = List.copyOf(behind);
        }

        /** An entry queued by no window. */
        Entry(
                final String group,
                final String id,
                final String kind,
                final String target,
                final Map<String, String> judged,
                final Changes changes,
                final State state,
                final Why why,
                final boolean resumed,
                final String story,
                final String caller,
                final List<Try> tries,
                final Instant notBefore,
                final PlanDue plan) {
            this(
                    group, id, kind, target, judged, changes, state, why, resumed, story, caller,
                    tries, notBefore, plan, "", List.of());
        }

        /** An entry with no plan's events. */
        Entry(
                final String group,
                final String id,
                final String kind,
                final String target,
                final Map<String, String> judged,
                final Changes changes,
                final State state,
                final Why why,
                final boolean resumed,
                final String story,
                final String caller,
                final List<Try> tries,
                final Instant notBefore) {
            this(
                    group,
                    id,
                    kind,
                    target,
                    judged,
                    changes,
                    state,
                    why,
                    resumed,
                    story,
                    caller,
                    tries,
                    notBefore,
                    PlanDue.NONE);
        }

        /** An entry that may be sent at once. */
        Entry(
                final String group,
                final String id,
                final String kind,
                final String target,
                final Map<String, String> judged,
                final Changes changes,
                final State state,
                final Why why,
                final boolean resumed,
                final String story,
                final String caller,
                final List<Try> tries) {
            this(
                    group, id, kind, target, judged, changes, state, why, resumed, story, caller,
                    tries, NOW);
        }

        /** The entry in the state given, its wait for the tracker ended by any change of state. */
        Entry to(final State next, final Why because) {
            return new Entry(
                    group, id, kind, target, judged, changes, next, because, resumed, story, caller,
                    tries, NOW, plan, window, behind);
        }

        Entry resumed(final boolean again) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, again, story, caller,
                    tries, notBefore, plan, window, behind);
        }

        Entry tried(final List<Try> all) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, story, caller,
                    all, notBefore, plan, window, behind);
        }

        /** The entry waiting, as it stands, until the time given. */
        Entry until(final Instant time) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, story, caller,
                    tries, time, plan, window, behind);
        }

        /** The entry with the plan's events of its moves as read before its write. */
        Entry planned(final PlanDue due) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, story, caller,
                    tries, notBefore, due, window, behind);
        }

        /**
         * The entry queued by the window given, behind the earlier pending groups of that window
         * that write one of its group's items.
         */
        Entry queued(final String by, final List<String> after) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, story, caller,
                    tries, notBefore, plan, by, after);
        }

        /** The entry judged on the versions given, those it names no more kept as they were. */
        Entry judged(final Map<String, String> versions) {
            return new Entry(
                    group, id, kind, target, versions, changes, state, why, resumed, story, caller,
                    tries, notBefore, plan, window, behind);
        }

        /** Whether it waits for the tracker, its wait passed or not. */
        boolean waits() {
            return !notBefore.equals(NOW);
        }

        /** The entry with its state taken as a try's end, the try kept without a forge's answer. */
        Entry ended(final State next, final Why because, final Instant at) {
            return ended(next, because, at, Answer.NONE);
        }

        /** The entry with its state taken as a try's end, the try kept with the forge's answer. */
        Entry ended(final State next, final Why because, final Instant at, final Answer answer) {
            return ended(new Try(at, next, because, answer));
        }

        /** The entry with its state taken as the end of the try given. */
        Entry ended(final Try tried) {
            final List<Try> more = new ArrayList<>(tries);
            more.add(tried);
            return to(tried.result(), tried.why()).tried(more);
        }
    }

    /**
     * Commands kept from another repository or branch, never run again.
     *
     * @param source where they were to be written
     * @param entries the commands, whole groups in order
     */
    record Earlier(Source source, List<Entry> entries) {}

    /**
     * The file.
     *
     * @param format its form
     * @param project the project
     * @param source where its commands are written
     * @param entries the commands, whole groups in order
     * @param earlier commands kept from other sources
     * @param recordsDue the commands of this source whose record on the tracker is still due
     * @param written the groups of this source written whole, oldest first, the newest {@link
     *     #MOST_WRITTEN} kept
     */
    record Document(
            int format,
            String project,
            Source source,
            List<Entry> entries,
            List<Earlier> earlier,
            List<RecordDue> recordsDue,
            List<Saved> written) {

        /** Copies the groups written. */
        Document {
            written = List.copyOf(written);
        }
    }

    /**
     * A group of this source written whole, kept after it left the commands so a caller can still
     * read how it ended, and so a later group of its window is judged on what it left.
     *
     * @param group the group's id
     * @param window the window whose save queued it, empty for an agent's or a run's
     * @param at when it was written, in UTC
     * @param revision the board's revision after it, empty when none was read
     * @param items the items it wrote, each once, in the order of its commands
     * @param left the version it left of each item it wrote, by item id; kept for a window's group,
     *     and for another only while a group queued behind it is pending, and only for an item
     *     whose version showed its write alone
     * @param note how the planner itself ended it after the tracker did not tell whether its write
     *     stood, {@link Note#NONE} for a group written as it was sent
     */
    record Saved(
            String group,
            String window,
            Instant at,
            String revision,
            List<String> items,
            Map<String, String> left,
            Note note) {

        /** Copies the items and the versions. */
        Saved {
            items = List.copyOf(items);
            left = Map.copyOf(left);
        }

        /** A group written as it was sent. */
        Saved(
                final String group,
                final String window,
                final Instant at,
                final String revision,
                final List<String> items,
                final Map<String, String> left) {
            this(group, window, at, revision, items, left, Note.NONE);
        }

        /** The same group, the versions it left no more kept. */
        Saved forgotten() {
            return left.isEmpty()
                    ? this
                    : new Saved(group, window, at, revision, items, Map.of(), note);
        }
    }

    /** How the planner itself ended a group kept written after the tracker told nothing of it. */
    enum Note {
        /** Written as it was sent: nothing to tell. */
        NONE,
        /** Found written on a board read after its untold try. */
        FOUND,
        /** Sent again on its own after its untold try, and written. */
        RESENT
    }

    /**
     * The mark of a command that stands written and whose records are not all written yet: for a
     * command of a task's group its record on the tracker naming the task, for one whose moves the
     * plan tells the plan's events of them. It is set in the same write that marks the command
     * done, and each of its two duties is cleared on its own once its record was written, so a stop
     * between the write and a record leaves that record for the next start and one written is never
     * written again by the mark. Its group stays in the file while it is kept.
     *
     * @param id the command's id
     * @param made the item a create made, empty for none
     * @param issues the issues made with that item
     * @param name whether the record naming the task is due
     * @param plan whether the plan's events of its moves are due
     */
    record RecordDue(String id, String made, List<String> issues, boolean name, boolean plan) {

        /** Copies the issues. */
        RecordDue {
            issues = List.copyOf(issues);
        }

        /** The mark of a task's command whose record naming the task alone is due. */
        RecordDue(final String id, final String made, final List<String> issues) {
            this(id, made, issues, true, false);
        }

        /**
         * The mark of a command written with what a create made, if anything, or null when neither
         * record is due.
         */
        static @Nullable RecordDue of(
                final Entry entry, final CommandOutcome.@Nullable Created created) {
            final boolean name = !entry.caller().isEmpty();
            final boolean plan = !entry.plan().none();
            if (!name && !plan) {
                return null;
            }
            return created == null
                    ? new RecordDue(entry.id(), "", List.of(), name, plan)
                    : new RecordDue(entry.id(), created.item(), created.issues(), name, plan);
        }

        /** The mark with one duty cleared, or null when none is left. */
        @Nullable RecordDue cleared(final boolean named) {
            final RecordDue left = new RecordDue(id, made, issues, name && !named, plan && named);
            return left.name() || left.plan() ? left : null;
        }

        /** What a create made, or null for none. */
        CommandOutcome.@Nullable Created created() {
            return made.isEmpty() ? null : new CommandOutcome.Created(made, issues);
        }
    }

    /**
     * The plan's events a command's moves are due to write, read when it was begun, before its
     * write, so a stop after the write still knows where each item came from, who moved it and why:
     * never read from the record at the next start, which has moved on by then.
     *
     * @param plan the id of the plan that ran when it was begun, empty for none
     * @param since the plan's revision then
     * @param moves its moves of the plan's items, in order
     */
    record PlanDue(String plan, long since, List<Move> moves) {

        /** No plan's events. */
        static final PlanDue NONE = new PlanDue("", 0, List.of());

        /** Copies the moves. */
        PlanDue {
            moves = List.copyOf(moves);
        }

        /** Whether no event is due. */
        boolean none() {
            return moves.isEmpty();
        }

        /** The plan's events of a save as the file keeps them. */
        static PlanDue of(final SaveMoves moves) {
            final List<Move> each = new ArrayList<>();
            for (final SaveMoves.Move move : moves.moves()) {
                final Maker maker = move.maker();
                each.add(
                        new Move(
                                move.item(),
                                move.story(),
                                move.from(),
                                move.to(),
                                maker.kind().name(),
                                maker.role() == null ? "" : maker.role(),
                                maker.task() == null ? "" : maker.task(),
                                move.reason().code(),
                                move.reason().text()));
            }
            return new PlanDue(moves.plan(), moves.since(), each);
        }

        /**
         * The moves as the plan takes them.
         *
         * @throws IllegalArgumentException for a move the plan could not have made
         */
        SaveMoves saveMoves() {
            final List<SaveMoves.Move> each = new ArrayList<>();
            for (final Move move : moves) {
                each.add(
                        new SaveMoves.Move(
                                move.item(),
                                move.story(),
                                move.from(),
                                move.to(),
                                new Maker(
                                        Maker.Kind.valueOf(move.maker()),
                                        move.role().isEmpty() ? null : move.role(),
                                        move.task().isEmpty() ? null : move.task()),
                                new Reason(move.code(), move.reason())));
            }
            return new SaveMoves(plan, since, each);
        }

        /** Whether the file may keep it: none, or moves the plan could have made, bounded. */
        boolean sound() {
            if (none()) {
                return plan.isEmpty() && since == 0;
            }
            if (!OutboxFile.item(plan)
                    || moves.size() > Written.Conflict.MOST
                    || moves.stream().anyMatch(move -> !move.bounded())) {
                return false;
            }
            try {
                final SaveMoves read = saveMoves();
                return read.moves().stream()
                        .noneMatch(move -> move.maker().kind() == Maker.Kind.PLANNER);
            } catch (final IllegalArgumentException unsound) {
                return false;
            }
        }
    }

    /**
     * One move of a command, as the plan's event of it names it.
     *
     * @param item the story's or issue's id
     * @param story the plan's story it belongs to
     * @param from the state before
     * @param to the state it gives
     * @param maker the maker's kind
     * @param role a task maker's role, empty for any other
     * @param task a task maker's offer, empty for any other
     * @param code the reason's code
     * @param reason the reason's words
     */
    record Move(
            String item,
            String story,
            String from,
            String to,
            String maker,
            String role,
            String task,
            String code,
            String reason) {

        /** Whether its ids and states are ones a store answers, short and without a space. */
        boolean bounded() {
            return OutboxFile.item(item)
                    && OutboxFile.item(story)
                    && shown(from)
                    && shown(to)
                    && (role.isEmpty() || OutboxFile.item(role))
                    && (task.isEmpty() || OutboxFile.item(task));
        }

        private static boolean shown(final String state) {
            return !state.isBlank()
                    && state.codePointCount(0, state.length()) <= MOST_SUBJECT
                    && state.codePoints().noneMatch(Character::isISOControl);
        }
    }

    /**
     * A command whose plan's events were due at the open.
     *
     * @param id the command's id
     * @param due its moves
     */
    record Unrecorded(String id, PlanDue due) {}

    /**
     * A command as the outbox tells it.
     *
     * @param id its id
     * @param kind its kind
     * @param target what it writes
     * @param state where it stands
     * @param why why it is refused or held, or null
     * @param places the places of a conflict, for the owner account; empty otherwise
     * @param changes what it writes, as data
     * @param judged the versions it was judged on, by item id; empty where none are kept
     */
    record Told(
            String id,
            String kind,
            String target,
            State state,
            @Nullable SaveFailure why,
            List<String> places,
            Changes changes,
            Map<String, String> judged) {

        /** Copies the versions. */
        Told {
            judged = Map.copyOf(judged);
        }

        /** A command told without the versions it was judged on. */
        Told(
                final String id,
                final String kind,
                final String target,
                final State state,
                final @Nullable SaveFailure why,
                final List<String> places,
                final Changes changes) {
            this(id, kind, target, state, why, places, changes, Map.of());
        }

        /** A command told without its changes. */
        Told(
                final String id,
                final String kind,
                final String target,
                final State state,
                final @Nullable SaveFailure why,
                final List<String> places) {
            this(id, kind, target, state, why, places, Changes.NONE);
        }
    }

    /**
     * A group not written whole, every command of it told.
     *
     * @param source where it is written
     * @param id the group's id
     * @param commands its commands in order, those done included
     * @param earlier whether it is kept from another source and never run
     * @param story the story whose run saves it, empty for a window's save
     * @param tries every try of it kept, oldest first
     */
    record Group(
            Source source,
            String id,
            List<Told> commands,
            boolean earlier,
            String story,
            List<Try> tries) {

        /** Copies the commands and the tries. */
        Group {
            commands = List.copyOf(commands);
            tries = List.copyOf(tries);
        }

        /** A group told without its tries. */
        Group(
                final Source source,
                final String id,
                final List<Told> commands,
                final boolean earlier,
                final String story) {
            this(source, id, commands, earlier, story, List.of());
        }
    }

    private final String project;
    private final Source source;
    private final OutboxFile disk;
    private final Clock clock;

    /** Takes the ids of the saves no longer kept. */
    private java.util.function.Consumer<List<String>> leaving = ids -> {};

    private List<Entry> entries = List.of();

    private List<Earlier> earlier = List.of();

    /** The marks of this source's commands whose record is still due, in the file's order. */
    private List<RecordDue> recordsDue = List.of();

    /** The groups of this source written whole, oldest first. */
    private List<Saved> written = List.of();

    private final Map<String, Command> live = new HashMap<>();

    /** The groups the planner sends again on its own after an untold try, while they run. */
    private final Set<String> resentUntold = new HashSet<>();

    /** When each command begun in this run began, by its id, until it ends. */
    private final Map<String, Instant> started = new HashMap<>();

    private boolean opened;
    private boolean closed;

    /** The commands of tasks' groups whose record was due at the open, not handed on yet. */
    private List<Unnamed> unnamed = List.of();

    /** The commands whose plan's events were due at the open, not handed on yet. */
    private List<Unrecorded> unrecorded = List.of();

    /**
     * A command of a task's group whose record was due at the open, which no run wrote.
     *
     * @param caller the task's name
     * @param command the command
     * @param created what it made, for a create whose making was kept; null otherwise
     */
    record Unnamed(String caller, Command command, CommandOutcome.@Nullable Created created) {}

    /**
     * The clock this outbox's tries are timed by.
     *
     * @return the clock
     */
    Clock clock() {
        return clock;
    }

    /**
     * The repository and branch this outbox's own groups are written to.
     *
     * @return the source
     */
    Source source() {
        return source;
    }

    /**
     * Keeps one project's commands in its state directory.
     *
     * @param environment the planner's environment, for the words of a local path
     * @param directory the project's state directory, where the work record lies
     * @param project the project
     * @param repository its repository
     * @param branch its branch, or null for none
     * @param files the platform's private files
     */
    CommandOutbox(
            final Map<String, String> environment,
            final Path directory,
            final String project,
            final String repository,
            final @Nullable String branch,
            final PrivateFiles files) {
        this(
                environment,
                directory,
                project,
                repository,
                branch,
                new DurableFile(files),
                Clock.systemUTC());
    }

    /** Keeps the commands with the given durable file, its tries timed by the system's clock. */
    CommandOutbox(
            final Map<String, String> environment,
            final Path directory,
            final String project,
            final String repository,
            final @Nullable String branch,
            final DurableFile durable) {
        this(environment, directory, project, repository, branch, durable, Clock.systemUTC());
    }

    /** Keeps the commands with the given durable file, its tries timed by the clock given. */
    CommandOutbox(
            final Map<String, String> environment,
            final Path directory,
            final String project,
            final String repository,
            final @Nullable String branch,
            final DurableFile durable,
            final Clock clock) {
        this.project = project;
        this.clock = clock;
        this.source = new Source(repository, branch == null ? "" : branch);
        this.disk =
                new OutboxFile(
                        project, directory.resolve(FILE), durable, LocalPaths.of(environment));
    }

    /**
     * The entries with every command named as its group's: a Labels correction once kept the fixed
     * id {@code labels}, which no held-save list tells, so such a command takes the id {@code
     * <group>/<place>} every other command has, its place among its group's commands, or the next
     * free one. Only a command of the Labels kind is named anew; entries already named so stay as
     * they are, so a second open changes nothing.
     *
     * @param entries the entries as read
     * @return the same entries, a Labels correction of the fixed id named anew
     */
    static List<Entry> ownIds(final List<Entry> entries) {
        if (entries.stream().noneMatch(CommandOutbox::legacyLabels)) {
            return entries;
        }
        final Set<String> taken = new HashSet<>();
        entries.forEach(entry -> taken.add(entry.id()));
        final Map<String, Integer> places = new HashMap<>();
        final List<Entry> named = new ArrayList<>(entries.size());
        for (final Entry entry : entries) {
            final int place = places.merge(entry.group(), 1, Integer::sum) - 1;
            if (!legacyLabels(entry)) {
                named.add(entry);
                continue;
            }
            int free = place;
            while (taken.contains(entry.group() + "/" + free)) {
                free++;
            }
            final String id = entry.group() + "/" + free;
            taken.add(id);
            named.add(
                    new Entry(
                            entry.group(),
                            id,
                            entry.kind(),
                            entry.target(),
                            entry.judged(),
                            entry.changes(),
                            entry.state(),
                            entry.why(),
                            entry.resumed(),
                            entry.story(),
                            entry.caller(),
                            entry.tries(),
                            entry.notBefore(),
                            entry.plan(),
                            entry.window(),
                            entry.behind()));
        }
        return List.copyOf(named);
    }

    /**
     * The commands kept aside, each Labels correction of the fixed id named as in {@link #ownIds}.
     */
    static List<Earlier> ownIdsKept(final List<Earlier> kept) {
        final List<Earlier> next = new ArrayList<>(kept.size());
        for (final Earlier each : kept) {
            final List<Entry> named = ownIds(each.entries());
            next.add(named == each.entries() ? each : new Earlier(each.source(), named));
        }
        return List.copyOf(next);
    }

    private static boolean legacyLabels(final Entry entry) {
        return LEGACY_LABELS_ID.equals(entry.id()) && LABELS_KIND.equals(entry.kind());
    }

    /**
     * Reads the file and settles every command the planner stopped in the middle of against a fresh
     * read of the items they name; writes the result before it answers.
     *
     * @param board reads the items named afresh from the tracker, by their ids, called only when a
     *     command was begun
     * @return each command settled, by id, with the state it took
     * @throws WorkRefusal for a file torn, forged, of another project, of a newer form, too large
     *     or not the account's own, or one that cannot be written
     */
    synchronized Map<String, State> open(final Function<Set<String>, Board> board) {
        open();
        if (opened) {
            throw new IllegalStateException("The outbox is open already.");
        }
        final Document read = disk.read();
        // Named before the source is judged, so a command kept aside is named as one of this one.
        List<Entry> now = read == null ? List.of() : ownIds(read.entries());
        List<Earlier> kept = read == null ? List.of() : ownIdsKept(read.earlier());
        List<RecordDue> due = read == null ? List.of() : read.recordsDue();
        List<Saved> saved = read == null ? List.of() : read.written();
        if (read != null && !read.source().equals(source)) {
            // Written to another source: no group of this one is judged behind them.
            saved = List.of();
            kept = OutboxRecovery.keptAside(kept, read.source(), now, clock);
            now = List.of();
            // Its items are another source's, which this one never writes to.
            due = List.of();
        }
        final Map<String, State> settled = new LinkedHashMap<>();
        now = OutboxRecovery.settledAtOpen(now, board, settled, clock);
        // Each record due from before the stop, then each of a command found standing now.
        final Map<String, RecordDue> marks = new LinkedHashMap<>();
        due.forEach(mark -> marks.put(mark.id(), mark));
        final List<Unnamed> found = new ArrayList<>();
        final List<Unrecorded> toRecord = new ArrayList<>();
        for (final Entry entry : now) {
            if (settled.get(entry.id()) == State.DONE) {
                final @Nullable RecordDue standing = RecordDue.of(entry, null);
                if (standing != null) {
                    marks.putIfAbsent(entry.id(), standing);
                }
            }
            final RecordDue mark = marks.get(entry.id());
            if (mark != null && mark.name()) {
                found.add(new Unnamed(entry.caller(), command(entry), mark.created()));
            }
            if (mark != null && mark.plan()) {
                toRecord.add(new Unrecorded(entry.id(), entry.plan()));
            }
        }
        final List<RecordDue> nextDue = List.copyOf(marks.values());
        final Document next =
                new Document(
                        FORMAT,
                        project,
                        source,
                        OutboxRecovery.pruned(now, nextDue),
                        OutboxRecovery.prunedKept(kept),
                        nextDue,
                        saved);
        if (read == null
                ? !next.entries().isEmpty() || !next.earlier().isEmpty()
                : !next.equals(read)) {
            disk.write(next, MOST, () -> {});
        }
        entries = next.entries();
        earlier = next.earlier();
        recordsDue = next.recordsDue();
        written = next.written();
        unnamed = List.copyOf(found);
        unrecorded = List.copyOf(toRecord);
        opened = true;
        return settled;
    }

    /**
     * Queues a group, every command waiting, and writes it before any call of it.
     *
     * @param group the group
     * @throws IllegalArgumentException for a group or command id the outbox holds already
     * @throws WorkRefusal when the file has no room for it, kept free of a reserve, or cannot be
     *     written: then nothing of the group is queued; or when the file was written but its
     *     directory not synced: then the group is queued and may run after a restart
     */
    synchronized void enqueue(final CommandGroup group) {
        running();
        final Set<String> held = ids();
        final Set<String> groups = new HashSet<>();
        entries.forEach(entry -> groups.add(entry.group()));
        earlier.forEach(each -> each.entries().forEach(entry -> groups.add(entry.group())));
        if (groups.contains(group.id())) {
            throw new IllegalArgumentException("The outbox holds the group " + group.id() + ".");
        }
        final List<Entry> added = new ArrayList<>();
        for (final Command command : group.commands()) {
            if (held.contains(command.id())) {
                throw new IllegalArgumentException(
                        "The outbox holds the command " + command.id() + ".");
            }
            added.add(
                    OutboxStates.entry(
                            group.id(),
                            command,
                            source.repository(),
                            group.story(),
                            group.caller()));
        }
        final List<String> behind = behind(group.window(), added);
        final List<Entry> next = new ArrayList<>(entries);
        added.forEach(entry -> next.add(entry.queued(group.window(), behind)));
        // The groups kept written are the first to give way, oldest first, so a save always fits.
        List<Saved> keep = written;
        Document document = new Document(FORMAT, project, source, next, earlier, recordsDue, keep);
        while (worst(document) > MOST - RESERVE && !keep.isEmpty()) {
            keep = keep.subList(1, keep.size());
            document = new Document(FORMAT, project, source, next, earlier, recordsDue, keep);
        }
        if (worst(document) > MOST - RESERVE) {
            throw disk.unavailable("The outbox has no room for this save.");
        }
        final List<Saved> kept = keep;
        disk.write(
                document,
                MOST,
                () -> {
                    entries = List.copyOf(next);
                    went(written, kept);
                    written = List.copyOf(kept);
                    group.commands().forEach(command -> live.put(command.id(), command));
                });
    }

    /**
     * The groups of a window, pending now, that write an item the new group's commands are judged
     * on, in the order taken; none for a group of no window.
     */
    private List<String> behind(final String window, final List<Entry> added) {
        if (window.isEmpty()) {
            return List.of();
        }
        final Set<String> items = new HashSet<>();
        added.forEach(entry -> items.addAll(entry.judged().keySet()));
        final Set<String> found = new java.util.LinkedHashSet<>();
        for (final Entry entry : entries) {
            if (entry.window().equals(window)
                    && (entry.state() == State.QUEUED || entry.state() == State.IN_FLIGHT)
                    && items.contains(entry.target())) {
                found.add(entry.group());
            }
        }
        return List.copyOf(found);
    }

    /**
     * Puts the commands of a group not begun yet on the versions the groups it was queued behind
     * left of the items they wrote, the later group's over the earlier's, and writes them so before
     * any call of the group: the person's own earlier move is then no change to refuse it for,
     * while a change by anyone else since is still refused. An item no group behind it left a
     * version of, as one refused, held or not read after its write, keeps the version it was judged
     * on.
     *
     * @param group the group's id
     * @return whether a command was put on another version
     */
    synchronized boolean rebase(final String group) {
        running();
        final List<Entry> of = group(group);
        final Map<String, String> left = new HashMap<>();
        for (final String earlier : of.getFirst().behind()) {
            written.stream()
                    .filter(saved -> saved.group().equals(earlier))
                    .findFirst()
                    .ifPresent(saved -> left.putAll(saved.left()));
        }
        if (left.isEmpty()) {
            return false;
        }
        final Map<Integer, Entry> moved = new LinkedHashMap<>();
        final Map<String, Command> commands = new HashMap<>();
        for (final Entry entry : of) {
            if (entry.state() != State.QUEUED) {
                continue;
            }
            final Map<String, String> judged = new LinkedHashMap<>(entry.judged());
            boolean changed = false;
            for (final Map.Entry<String, String> item : judged.entrySet()) {
                final @Nullable String now = left.get(item.getKey());
                if (now != null && !now.equals(item.getValue())) {
                    item.setValue(now);
                    changed = true;
                }
            }
            if (!changed) {
                continue;
            }
            moved.put(at(entry.id()), entry.judged(judged));
            final @Nullable Command kept = live.get(entry.id());
            if (kept != null) {
                final Map<String, org.fuin.porelo.planner.store.Version> versions = new HashMap<>();
                left.forEach(
                        (id, value) ->
                                versions.put(id, new org.fuin.porelo.planner.store.Version(value)));
                commands.put(entry.id(), org.fuin.porelo.planner.store.Rebasing.of(kept, versions));
            }
        }
        if (moved.isEmpty()) {
            return false;
        }
        replaceEach(moved, false);
        live.putAll(commands);
        return true;
    }

    /**
     * Keeps a group of this source written whole, so a caller can still read how it ended and a
     * group queued behind it is judged on what it left; the newest {@link #MOST_WRITTEN} are kept,
     * the versions of a window's group with it, those of another only while a group pending names
     * it among those it is behind.
     *
     * @param group the group's id
     * @param window the window whose save queued it, empty for none
     * @param revision the board's revision after it, empty when none was read
     * @param items the items it wrote, each once, in order
     * @param left the version it left of each item it wrote whose version showed its write alone
     */
    synchronized void keep(
            final String group,
            final String window,
            final String revision,
            final List<String> items,
            final Map<String, String> left) {
        running();
        final Set<String> needed = new HashSet<>();
        entries.stream()
                .filter(e -> e.state() == State.QUEUED || e.state() == State.IN_FLIGHT)
                .forEach(e -> needed.addAll(e.behind()));
        final List<Saved> next = new ArrayList<>();
        for (final Saved saved : written) {
            if (!saved.group().equals(group)) {
                next.add(
                        needed.contains(saved.group()) || !saved.window().isEmpty()
                                ? saved
                                : saved.forgotten());
            }
        }
        final Map<String, String> versions = new LinkedHashMap<>(left);
        versions.keySet().retainAll(new HashSet<>(items));
        final Saved saved =
                new Saved(
                        group,
                        window,
                        clock.instant(),
                        revision,
                        List.copyOf(new java.util.LinkedHashSet<>(items)),
                        needed.contains(group) || !window.isEmpty() ? versions : Map.of(),
                        resentUntold.contains(group) ? Note.RESENT : Note.NONE);
        next.add(saved);
        List<Saved> kept =
                next.size() > MOST_WRITTEN
                        ? next.subList(next.size() - MOST_WRITTEN, next.size())
                        : next;
        Document document =
                new Document(FORMAT, project, source, entries, earlier, recordsDue, kept);
        while (worst(document) > MOST - RESERVE && kept.size() > 1) {
            kept = kept.subList(1, kept.size());
            document = new Document(FORMAT, project, source, entries, earlier, recordsDue, kept);
        }
        final List<Saved> settled = List.copyOf(kept);
        disk.write(
                document,
                MOST,
                () -> {
                    went(next, settled);
                    written = settled;
                });
    }

    /**
     * Tells each save that leaves those kept, once the file holds it no more.
     *
     * @param listener takes their ids
     */
    synchronized void onLeft(final java.util.function.Consumer<List<String>> listener) {
        leaving = listener;
    }

    /** Tells the saves of the one list the other no longer holds. */
    private void went(final List<Saved> before, final List<Saved> after) {
        final List<String> ids = new ArrayList<>(before.stream().map(Saved::group).toList());
        after.forEach(saved -> ids.remove(saved.group()));
        left(ids);
    }

    private void left(final List<String> ids) {
        if (ids.isEmpty()) {
            return;
        }
        try {
            leaving.accept(ids);
        } catch (final RuntimeException unkept) {
            // Only what a later question about the save is told is lost, never the save.
            LOG.warn(
                    "A save that left project {} is not remembered: {}",
                    LogText.of(project),
                    LogText.of(String.valueOf(unkept.getMessage())));
        }
    }

    /**
     * The group of this source kept written whole, if the outbox keeps it still.
     *
     * @param group the group's id
     * @return the group as kept
     */
    synchronized java.util.Optional<Saved> saved(final String group) {
        return written.stream().filter(saved -> saved.group().equals(group)).findFirst();
    }

    /**
     * The version the newest group of a window written whole left of each item, of the groups the
     * file keeps: what the window's own last save made of the item.
     *
     * @param window the window's id
     * @return the versions, by item id; empty for no window
     */
    synchronized Map<String, String> left(final String window) {
        final Map<String, String> left = new HashMap<>();
        if (!window.isEmpty()) {
            written.stream()
                    .filter(saved -> saved.window().equals(window))
                    .forEach(saved -> left.putAll(saved.left()));
        }
        return left;
    }

    /**
     * The window whose save queued a group of this source.
     *
     * @param group the group's id
     * @return the window's id, empty for none
     */
    synchronized String window(final String group) {
        return group(group).getFirst().window();
    }

    /**
     * Marks a command begun, written before the store is called for it.
     *
     * @param id the command's id
     * @throws IllegalStateException for a command not waiting, or one whose group holds a command
     *     before it not written
     */
    synchronized void begin(final String id) {
        begin(List.of(id));
    }

    /**
     * Marks several commands of one group begun in one write of the file, before the store is
     * called for them together; each may then stand, as one begun alone may.
     *
     * @param ids the commands' ids, in their group's order
     * @throws IllegalStateException for a command not waiting, or one whose group holds a command
     *     before it neither written nor begun with it; then none is marked
     */
    synchronized void begin(final List<String> ids) {
        begin(ids, Map.of());
    }

    /**
     * Marks several commands of one group begun in one write of the file, each with the plan's
     * events of its moves read before its write, as {@link #begin(List)} does.
     *
     * @param ids the commands' ids, in their group's order
     * @param plan the plan's events of each command's moves, by its id; a command not named has
     *     none
     * @throws IllegalStateException as {@link #begin(List)} does
     */
    synchronized void begin(final List<String> ids, final Map<String, PlanDue> plan) {
        running();
        final Set<String> together = new HashSet<>(ids);
        final Map<Integer, Entry> begun = new LinkedHashMap<>();
        for (final String id : ids) {
            final int at = at(id);
            final Entry entry = entries.get(at);
            if (entry.state() != State.QUEUED) {
                throw new IllegalStateException("The command " + id + " is not waiting.");
            }
            if (entry.waits() && entry.notBefore().isAfter(clock.instant())) {
                throw new IllegalStateException(
                        "The command " + id + " waits for the tracker until " + entry.notBefore());
            }
            for (int before = at - 1;
                    before >= 0 && entries.get(before).group().equals(entry.group());
                    before--) {
                final Entry earlier = entries.get(before);
                if (earlier.state() != State.DONE && !together.contains(earlier.id())) {
                    throw new IllegalStateException(
                            "The command " + id + " waits on one before it in its group.");
                }
            }
            begun.put(
                    at,
                    entry.to(State.IN_FLIGHT, Why.NONE)
                            .planned(plan.getOrDefault(id, PlanDue.NONE)));
        }
        final Instant at = clock.instant();
        replaceEach(begun, false);
        ids.forEach(id -> started.put(id, at));
    }

    /**
     * Marks a command written.
     *
     * @param id the command's id
     */
    synchronized void done(final String id) {
        done(List.of(id));
    }

    /**
     * Marks several begun commands written in one write of the file.
     *
     * @param ids the commands' ids
     * @throws IllegalStateException for a command not begun; then none is marked
     */
    synchronized void done(final List<String> ids) {
        done(ids, Map.of());
    }

    /**
     * Marks several begun commands written in one write of the file, each of a task's group with
     * its record due, kept with what a create of them made, until {@link #recorded} is told, and
     * each with moves the plan tells with its events due until {@link #planned} is told.
     *
     * @param ids the commands' ids
     * @param created what each create of them made, by the command's id
     * @throws IllegalStateException for a command not begun; then none is marked
     */
    synchronized void done(
            final List<String> ids, final Map<String, CommandOutcome.Created> created) {
        running();
        final Map<Integer, Entry> written = new LinkedHashMap<>();
        final List<RecordDue> due = new ArrayList<>(recordsDue);
        for (final String id : ids) {
            final int at = inFlight(id);
            final Entry entry = entries.get(at);
            written.put(at, entry.to(State.DONE, Why.NONE));
            final @Nullable RecordDue mark = RecordDue.of(entry, created.get(id));
            if (mark != null) {
                due.add(mark);
            }
        }
        replaceEach(written, true, due);
        ids.forEach(started::remove);
    }

    /**
     * Removes the marks of commands whose record was written, in one write of the file; a group
     * written whole then leaves it. A command with no mark is passed over.
     *
     * @param ids the commands' ids
     */
    synchronized void recorded(final List<String> ids) {
        cleared(ids, true);
    }

    /**
     * Clears the plan's events due of commands whose events are in the plan's log, or can never be,
     * in one write of the file; a group written whole with no record left due then leaves it. A
     * command with no such duty is passed over.
     *
     * @param ids the commands' ids
     */
    synchronized void planned(final List<String> ids) {
        cleared(ids, false);
    }

    /** Clears one duty of the marks of the commands named, those left with none removed. */
    private void cleared(final List<String> ids, final boolean named) {
        running();
        final Set<String> of = new HashSet<>(ids);
        final List<RecordDue> due = new ArrayList<>();
        boolean changed = false;
        for (final RecordDue mark : recordsDue) {
            if (!of.contains(mark.id()) || !(named ? mark.name() : mark.plan())) {
                due.add(mark);
                continue;
            }
            changed = true;
            final @Nullable RecordDue left = mark.cleared(named);
            if (left != null) {
                due.add(left);
            }
        }
        if (changed) {
            replaceEach(Map.of(), true, due);
        }
    }

    /**
     * Ends a command the store's call failed for. Refused before writing, it is refused; one that
     * may have written is done when the board shows every part of it, a task's with its record due,
     * and held otherwise. The commands waiting after it in its group are held.
     *
     * @param id the command's id
     * @param cause what the call threw
     * @param mayHaveWritten whether the command may stand in part
     * @param board the board read after the failure, or null when none was read
     * @return the state the command took
     */
    synchronized State refused(
            final String id,
            final Throwable cause,
            final boolean mayHaveWritten,
            final @Nullable Board board) {
        return refused(id, cause, mayHaveWritten, board, false);
    }

    /**
     * Ends a command the store's call failed for, as {@link #refused(String, Throwable, boolean,
     * Board)} does; one held whose outcome the tracker did not tell keeps its try marked untold,
     * with when it began.
     *
     * @param id the command's id
     * @param cause what the call threw
     * @param mayHaveWritten whether the command may stand in part
     * @param board the board read after the failure, or null when none was read
     * @param untold whether the tracker did not tell whether the command stands
     * @return the state the command took
     */
    synchronized State refused(
            final String id,
            final Throwable cause,
            final boolean mayHaveWritten,
            final @Nullable Board board,
            final boolean untold) {
        running();
        final int at = inFlight(id);
        final Entry entry = entries.get(at);
        final Why why = Why.of(cause);
        // A command begun before this run may stand in part, whatever refuses it now.
        final boolean may = mayHaveWritten || entry.resumed();
        if (may && board != null && OutboxRecovery.shows(command(entry), board)) {
            final List<RecordDue> due = new ArrayList<>(recordsDue);
            final @Nullable RecordDue mark = RecordDue.of(entry, null);
            if (mark != null) {
                due.add(mark);
            }
            replaceEach(Map.of(at, entry.to(State.DONE, Why.NONE)), true, due);
            started.remove(id);
            return State.DONE;
        }
        return ended(at, may ? State.HELD : State.REFUSED, why, Answer.of(cause), may && untold);
    }

    /**
     * Ends a command whose item moved at places it writes or read: nothing of it was written, so it
     * is refused for the owner account with the places, and those waiting after it are held. A
     * command begun before this run may stand in part, so it is held instead.
     *
     * @param id the command's id
     * @param places the places, by their fixed names
     */
    synchronized void conflict(final String id, final List<String> places) {
        conflict(id, places, entries.get(inFlight(id)).target());
    }

    /**
     * Ends a command as {@link #conflict(String, List)} does, naming the item that moved, which may
     * be another than the one it writes, as the story a moved issue left.
     *
     * @param id the command's id
     * @param places the places, by their fixed names
     * @param moved the id of the item that moved
     */
    synchronized void conflict(final String id, final List<String> places, final String moved) {
        running();
        final int at = inFlight(id);
        final Entry entry = entries.get(at);
        ended(
                at,
                entry.resumed() ? State.HELD : State.REFUSED,
                new Why("Changed", OutboxRecovery.subject(moved), "", places),
                Answer.NONE,
                false);
    }

    /**
     * Holds a group for the owner account: each command of it waiting or begun is held with the
     * reason given, one begun as may stand in part; those done stay done.
     *
     * @param group the group's id
     * @param why why it is held
     */
    synchronized void hold(final String group, final Throwable why) {
        running();
        final List<Entry> of = group(group);
        final Why because = Why.of(why);
        final Answer answer = Answer.of(why);
        final Instant at = clock.instant();
        final List<Entry> held = new ArrayList<>();
        boolean tried = false;
        for (final Entry entry : of) {
            if (entry.state() == State.QUEUED || entry.state() == State.IN_FLIGHT) {
                // The try ends at the first command not written; those behind it wait on it.
                held.add(
                        (tried
                                        ? entry.to(State.HELD, because)
                                        : entry.ended(State.HELD, because, at, answer))
                                .resumed(entry.resumed() || entry.state() == State.IN_FLIGHT));
                tried = true;
            } else {
                held.add(entry);
            }
        }
        replace(at(of.getFirst().id()), held, false);
        of.forEach(entry -> started.remove(entry.id()));
    }

    /**
     * The story whose run saves a group of this source.
     *
     * @param group the group's id
     * @return the story's id, empty for a window's save
     */
    synchronized String story(final String group) {
        return group(group).getFirst().story();
    }

    /**
     * The task whose call made a group of this source.
     *
     * @param group the group's id
     * @return the task's name, empty for the window's save
     */
    synchronized String caller(final String group) {
        return group(group).getFirst().caller();
    }

    /**
     * The project the outbox is of.
     *
     * @return its name
     */
    String project() {
        return project;
    }

    /**
     * Takes the commands of tasks' groups whose record was due at the open: those marked done whose
     * record a stop cut off, and those in flight at a stop and found standing then. Their writes
     * stand, but no run named them, so the runner names them when it resumes and marks each with
     * {@link #recorded}; one not marked is handed on again at the next open.
     *
     * @return each such command with its caller, in the file's order; then none until the next open
     */
    synchronized List<Unnamed> unnamed() {
        final List<Unnamed> taken = unnamed;
        unnamed = List.of();
        return taken;
    }

    /**
     * Takes the commands whose plan's events were due at the open: those marked done whose events a
     * stop cut off, and those in flight at a stop and found standing then. The runner records each
     * when it resumes and clears it with {@link #planned}; one not cleared is handed on again at
     * the next open.
     *
     * @return each such command with its moves, in the file's order; then none until the next open
     */
    synchronized List<Unrecorded> unrecorded() {
        final List<Unrecorded> taken = unrecorded;
        unrecorded = List.of();
        return taken;
    }

    /**
     * Puts a begun command back to wait, when its call ended before writing anything, such as when
     * the store was busy: it is taken again, never refused.
     *
     * @param id the command's id
     */
    synchronized void requeue(final String id) {
        requeue(List.of(id));
    }

    /**
     * Puts several begun commands back to wait in one write of the file, when none of them was
     * sent, such as those behind a command of a group written together that failed or conflicted.
     *
     * @param ids the commands' ids
     * @throws IllegalStateException for a command not begun; then none is put back
     */
    synchronized void requeue(final List<String> ids) {
        if (ids.isEmpty()) {
            return;
        }
        running();
        final Map<Integer, Entry> waiting = new LinkedHashMap<>();
        for (final String id : ids) {
            final int at = inFlight(id);
            waiting.put(at, entries.get(at).to(State.QUEUED, Why.NONE));
        }
        replaceEach(waiting, false);
    }

    /**
     * Puts begun commands back to wait for the tracker, in one write of the file, when the tracker
     * limited its calls and turned them away before writing anything of them: each waits until the
     * wait given has passed, and is then sent again by the planner itself.
     *
     * @param ids the commands' ids, in their group's order
     * @param wait how long the tracker asked not to be asked again
     * @return when they may be sent again, in UTC
     * @throws IllegalStateException for a command not begun; then none is put back
     */
    synchronized Instant waitFor(final List<String> ids, final java.time.Duration wait) {
        running();
        final Instant until = clock.instant().plus(wait);
        final Map<Integer, Entry> waiting = new LinkedHashMap<>();
        for (final String id : ids) {
            final int at = inFlight(id);
            waiting.put(at, entries.get(at).to(State.QUEUED, Why.NONE).until(until));
        }
        replaceEach(waiting, false);
        return until;
    }

    /**
     * The groups of this source the tracker's wait held back whose wait has passed, in order: the
     * planner sends them again itself.
     *
     * @return their ids
     */
    synchronized List<String> due() {
        final Instant now = clock.instant();
        return next().stream()
                .filter(e -> e.waits() && !e.notBefore().isAfter(now))
                .map(Entry::group)
                .toList();
    }

    /**
     * The earliest time a group of this source waits for the tracker until, passed or not.
     *
     * @return the time, or empty when no group waits for the tracker
     */
    synchronized java.util.Optional<Instant> nextWait() {
        return next().stream().filter(Entry::waits).map(Entry::notBefore).min(Instant::compareTo);
    }

    /**
     * Every group of this source still to be sent, in the file's order, one waiting for the tracker
     * among them; a group held for a person is not.
     *
     * @return their ids
     */
    synchronized List<String> toSend() {
        return next().stream().map(Entry::group).toList();
    }

    /** Each group's next command not written, when it waits, in the file's order. */
    private List<Entry> next() {
        final List<Entry> next = new ArrayList<>();
        String group = null;
        for (final Entry entry : entries) {
            if (entry.group().equals(group) || entry.state() == State.DONE) {
                continue;
            }
            group = entry.group();
            if (entry.state() == State.QUEUED) {
                next.add(entry);
            }
        }
        return next;
    }

    /**
     * Removes a group none of whose commands was begun, such as one refused at its judgment, which
     * the caller is answered for and which is never run.
     *
     * @param group the group's id
     */
    synchronized void unqueue(final String group) {
        running();
        final List<Entry> of = group(group);
        if (of.stream().anyMatch(e -> e.state() != State.QUEUED || e.resumed())) {
            throw new IllegalStateException("The group " + group + " was begun.");
        }
        removed(group, earlier);
    }

    /**
     * Tells whether a command was begun before this run, so it may stand already.
     *
     * @param id the command's id
     * @return true when it was begun before
     */
    synchronized boolean resumed(final String id) {
        return entries.get(at(id)).resumed();
    }

    /**
     * Tells whether none of a group's commands was begun, in this run or before.
     *
     * @param group the group's id
     * @return true when every command waits and none was begun before
     */
    synchronized boolean fresh(final String group) {
        return group(group).stream().allMatch(e -> e.state() == State.QUEUED && !e.resumed());
    }

    /**
     * Tells whether this source holds a run's group the store refused before it wrote anything:
     * none of its commands done or begun, its first refused, or held for a refusal given before
     * writing such as a busy store, and the rest held unbegun behind it.
     *
     * @param group the group's id
     * @param story the story whose run saved it
     * @return true for such a group of that story
     */
    synchronized boolean refusedUnwritten(final String group, final String story) {
        final List<Entry> of = entries.stream().filter(e -> e.group().equals(group)).toList();
        if (of.isEmpty() || !of.getFirst().story().equals(story)) {
            return false;
        }
        final Entry first = of.getFirst();
        final boolean unwritten =
                first.state() == State.REFUSED
                        || first.state() == State.HELD
                                && StoreException.BEFORE_WRITING.contains(first.why().name());
        if (!unwritten || first.resumed()) {
            return false;
        }
        return of.stream().skip(1).allMatch(e -> e.state() == State.HELD && !e.resumed());
    }

    /**
     * Tells whether a group could be dropped now: one of its commands refused or held, and none
     * waiting or begun.
     *
     * @param group the group's id
     * @return true for such a group of this source; false for one the outbox does not hold
     */
    synchronized boolean droppable(final String group) {
        running();
        final List<Entry> of = entries.stream().filter(e -> e.group().equals(group)).toList();
        return of.stream().anyMatch(e -> e.state() == State.REFUSED || e.state() == State.HELD)
                && of.stream()
                        .noneMatch(e -> e.state() == State.QUEUED || e.state() == State.IN_FLIGHT);
    }

    /**
     * Drops a group the owner account gives up, or the board already settles: only one with a
     * command refused or held, and none waiting or begun.
     *
     * @param group the group's id
     */
    synchronized void drop(final String group) {
        running();
        final List<Entry> of = all(group);
        if (of.stream().noneMatch(e -> e.state() == State.REFUSED || e.state() == State.HELD)
                || of.stream()
                        .anyMatch(e -> e.state() == State.QUEUED || e.state() == State.IN_FLIGHT)) {
            throw new IllegalStateException("The group " + group + " is not held.");
        }
        final List<Earlier> kept = new ArrayList<>();
        for (final Earlier each : earlier) {
            final List<Entry> left =
                    each.entries().stream().filter(e -> !e.group().equals(group)).toList();
            if (!left.isEmpty()) {
                kept.add(new Earlier(each.source(), left));
            }
        }
        removed(group, kept);
        left(List.of(group));
        LOG.info("Dropped the held group {} of project {}", LogText.of(group), LogText.of(project));
    }

    /**
     * Takes a held window's group whose untold write the board shows written out of the file and
     * keeps it written, in one write of the file, as a group the runner wrote whole is kept: its
     * state then reads saved with the items it wrote or made. Only a group of this source with a
     * command refused or held and none waiting or begun.
     *
     * @param group the group's id
     * @param revision the revision of the board that showed it written, empty for none
     * @param items the items it wrote or made, each an item's id
     * @throws IllegalStateException for a group not held
     */
    synchronized void landed(final String group, final String revision, final List<String> items) {
        running();
        final List<Entry> of = group(group);
        if (of.stream().noneMatch(e -> e.state() == State.REFUSED || e.state() == State.HELD)
                || of.stream()
                        .anyMatch(e -> e.state() == State.QUEUED || e.state() == State.IN_FLIGHT)) {
            throw new IllegalStateException("The group " + group + " is not held.");
        }
        final List<Entry> left = entries.stream().filter(e -> !e.group().equals(group)).toList();
        final Set<String> ids = new HashSet<>();
        of.forEach(e -> ids.add(e.id()));
        final List<RecordDue> due =
                recordsDue.stream().filter(mark -> !ids.contains(mark.id())).toList();
        final List<Saved> next = new ArrayList<>();
        written.stream().filter(saved -> !saved.group().equals(group)).forEach(next::add);
        final boolean shown =
                revision.length() <= 200 && revision.chars().allMatch(c -> c >= '!' && c <= '~');
        next.add(
                new Saved(
                        group,
                        of.getFirst().window(),
                        clock.instant(),
                        shown ? revision : "",
                        List.copyOf(new java.util.LinkedHashSet<>(items)),
                        Map.of(),
                        Note.FOUND));
        List<Saved> kept =
                next.size() > MOST_WRITTEN
                        ? next.subList(next.size() - MOST_WRITTEN, next.size())
                        : next;
        Document document = new Document(FORMAT, project, source, left, earlier, due, kept);
        while (worst(document) > MOST - RESERVE && kept.size() > 1) {
            kept = kept.subList(1, kept.size());
            document = new Document(FORMAT, project, source, left, earlier, due, kept);
        }
        final List<Saved> settled = List.copyOf(kept);
        disk.write(
                document,
                MOST,
                () -> {
                    of.forEach(e -> live.remove(e.id()));
                    entries = left;
                    recordsDue = due;
                    went(next, settled);
                    written = settled;
                });
        LOG.info(
                "Kept the held group {} of project {} written, as the board shows it",
                LogText.of(group),
                LogText.of(project));
    }

    /**
     * Sends a held group again on the planner's own judgment after an untold try, as {@link
     * #resend(String)} does; kept written by this run, it is noted as sent again on its own.
     *
     * @param group the group's id
     * @throws IllegalStateException for a group not held, or one kept from another source
     */
    synchronized void resendUntold(final String group) {
        resend(group);
        resentUntold.add(group);
    }

    /**
     * Ends the planner's own resend of a group: a later write of it is noted no more.
     *
     * @param group the group's id
     */
    synchronized void resentUntold(final String group) {
        resentUntold.remove(group);
    }

    /**
     * Sends a held group again: its refused and held commands wait again, each with the versions it
     * was judged on; one held may stand in part from before.
     *
     * @param group the group's id
     * @throws IllegalStateException for a group not held, or one kept from another source, which is
     *     named
     * @throws WorkRefusal when the file would have no room for it, kept free of a reserve, as a
     *     queued group has none; then the group stays as it was
     */
    synchronized void resend(final String group) {
        running();
        resentUntold.remove(group);
        for (final Earlier each : earlier) {
            if (each.entries().stream().anyMatch(e -> e.group().equals(group))) {
                throw new IllegalStateException(
                        "The group "
                                + group
                                + " was queued for "
                                + each.source().repository()
                                + (each.source().branch().isEmpty()
                                        ? ""
                                        : " on " + each.source().branch())
                                + ", not this source.");
            }
        }
        final List<Entry> of = group(group);
        if (!of.getFirst().story().isEmpty()) {
            throw new IllegalStateException(
                    "The group "
                            + group
                            + " is saved by the run of "
                            + of.getFirst().story()
                            + ", which repairs it after its halt.");
        }
        if (of.stream().noneMatch(e -> e.state() == State.REFUSED || e.state() == State.HELD)) {
            throw new IllegalStateException("The group " + group + " is not held.");
        }
        final int at = at(of.getFirst().id());
        final List<Entry> again = new ArrayList<>();
        for (final Entry entry : of) {
            again.add(
                    entry.state() == State.DONE
                            ? entry
                            : entry.to(State.QUEUED, Why.NONE)
                                    .resumed(entry.resumed() || entry.state() == State.HELD));
        }
        final List<Entry> next = new ArrayList<>(entries);
        for (int i = 0; i < again.size(); i++) {
            next.set(at + i, again.get(i));
        }
        // A resend's try grows the file as a queued group's does, so it leaves the same reserve
        // free; the tries a command keeps bound only how much one command grows it.
        if (worst(new Document(FORMAT, project, source, next, earlier, recordsDue, written))
                > MOST - RESERVE) {
            throw disk.unavailable("The outbox has no room for this save.");
        }
        replace(at, again, false);
    }

    /**
     * The groups of this source whose next command waits and may be sent now, in order; one waiting
     * for the tracker is among them only once its wait has passed.
     *
     * @return their ids
     */
    synchronized List<String> waiting() {
        final List<Entry> next = next();
        // The clock is read only when a command waits for the tracker.
        final Instant now = next.stream().anyMatch(Entry::waits) ? clock.instant() : NOW;
        return next.stream().filter(e -> !e.notBefore().isAfter(now)).map(Entry::group).toList();
    }

    /**
     * A group of this source with every command told.
     *
     * @param group the group's id
     * @return its commands in order
     */
    synchronized List<Told> told(final String group) {
        return OutboxStates.groups(source, group(group), false).getFirst().commands();
    }

    /**
     * Every try of a group kept, of this source or another, oldest first.
     *
     * @param group the group's id
     * @return its tries
     */
    synchronized List<Try> tries(final String group) {
        final List<Try> tries = new ArrayList<>();
        all(group).forEach(entry -> tries.addAll(entry.tries()));
        return OutboxStates.oldestFirst(tries);
    }

    private List<Entry> group(final String group) {
        final List<Entry> of = entries.stream().filter(e -> e.group().equals(group)).toList();
        if (of.isEmpty()) {
            throw new IllegalStateException("The outbox holds no group " + group + " to run.");
        }
        return of;
    }

    private List<Entry> all(final String group) {
        final List<Entry> of = new ArrayList<>();
        entries.stream().filter(e -> e.group().equals(group)).forEach(of::add);
        earlier.forEach(
                each ->
                        each.entries().stream()
                                .filter(e -> e.group().equals(group))
                                .forEach(of::add));
        if (of.isEmpty()) {
            throw new IllegalStateException("The outbox holds no group " + group + ".");
        }
        return of;
    }

    /** Writes the file without the group, then forgets its commands in memory. */
    private void removed(final String group, final List<Earlier> kept) {
        final List<Entry> left = entries.stream().filter(e -> !e.group().equals(group)).toList();
        final List<Entry> gone = entries.stream().filter(e -> e.group().equals(group)).toList();
        final Set<String> ids = new HashSet<>();
        gone.forEach(e -> ids.add(e.id()));
        final List<RecordDue> due =
                recordsDue.stream().filter(mark -> !ids.contains(mark.id())).toList();
        disk.write(
                new Document(FORMAT, project, source, left, kept, due, written),
                MOST,
                () -> {
                    gone.forEach(e -> live.remove(e.id()));
                    entries = left;
                    earlier = kept;
                    recordsDue = due;
                });
    }

    /**
     * Ends the command at the index in the state given, and holds the commands of its group that
     * wait after it. One begun with it keeps its own state: the runner ends each command of a write
     * by its own outcome, and the next open settles one left begun.
     */
    private State ended(
            final int at,
            final State state,
            final Why why,
            final Answer answer,
            final boolean untold) {
        final Entry entry = entries.get(at);
        final List<Entry> ended = new ArrayList<>();
        final Instant now = clock.instant();
        final Instant begun = started.getOrDefault(entry.id(), NOW);
        ended.add(
                entry.ended(
                        new Try(
                                now,
                                state,
                                why,
                                answer,
                                begun.isAfter(now) ? NOW : begun,
                                untold)));
        for (int after = at + 1;
                after < entries.size() && entries.get(after).group().equals(entry.group());
                after++) {
            final Entry later = entries.get(after);
            ended.add(later.state() == State.QUEUED ? later.to(State.HELD, why) : later);
        }
        replace(at, ended, false);
        started.remove(entry.id());
        return state;
    }

    /**
     * The command an entry keeps, its rule only the versions it was judged on.
     *
     * @param entry the entry
     * @return the command
     */
    static Command command(final Entry entry) {
        return OutboxStates.command(entry);
    }

    /**
     * The bytes of a document as it would stand with every open command held for the longest
     * reason.
     *
     * @param document the document
     * @return the size of its file
     */
    static int worst(final Document document) {
        return OutboxFile.worst(document);
    }

    /**
     * The command to send: the one queued in this run with its own rules, or one read from the
     * file, checked only by the versions it was judged on, each read again from the store.
     *
     * @param id the command's id
     * @return the command
     */
    synchronized Command command(final String id) {
        final Command kept = live.get(id);
        return kept != null ? kept : command(entries.get(at(id)));
    }

    /**
     * The commands of a group still to be written that were queued in this run, with their rules,
     * or those read back from the file, without.
     *
     * @param group the group's id
     * @param queuedHere which of the two
     * @return the commands in order
     */
    synchronized List<Command> left(final String group, final boolean queuedHere) {
        return group(group).stream()
                .filter(entry -> entry.state() != State.DONE)
                .filter(entry -> live.containsKey(entry.id()) == queuedHere)
                .map(entry -> command(entry.id()))
                .toList();
    }

    /**
     * Every group not written whole, this source's first in order, then those kept from others.
     *
     * @return the groups, each with all of its commands
     */
    synchronized List<Group> pending() {
        final List<Group> groups = new ArrayList<>();
        for (final Group group : OutboxStates.groups(source, entries, false)) {
            // One written whole stays in the file only for its records due: it is not pending.
            if (group.commands().stream().anyMatch(told -> told.state() != State.DONE)) {
                groups.add(group);
            }
        }
        earlier.forEach(
                each -> groups.addAll(OutboxStates.groups(each.source(), each.entries(), true)));
        return List.copyOf(groups);
    }

    /** Refuses every later change, so a runner left from before writes nothing beside a new one. */
    @Override
    public synchronized void close() {
        closed = true;
    }

    // --- writing

    /** Says that a command became held for the person, with what it writes and why. */
    private void logHeld(final Entry entry) {
        LOG.info(
                "Held the {} command {} of group {} in project {} for {}: {} ({}{})",
                LogText.of(entry.kind()),
                LogText.of(entry.id()),
                LogText.of(entry.group()),
                LogText.of(project),
                LogText.of(entry.target()),
                LogText.of(entry.why().name()),
                LogText.of(entry.why().subject()),
                entry.why().places().isEmpty()
                        ? ""
                        : ", at " + LogText.of(String.join(", ", entry.why().places())));
    }

    private void replace(final int at, final List<Entry> with, final boolean prune) {
        final Map<Integer, Entry> each = new LinkedHashMap<>();
        for (int i = 0; i < with.size(); i++) {
            each.put(at + i, with.get(i));
        }
        replaceEach(each, prune);
    }

    /** Replaces the entries at the indexes given, in one write of the file. */
    private void replaceEach(final Map<Integer, Entry> with, final boolean prune) {
        replaceEach(with, prune, recordsDue);
    }

    /** Replaces the entries at the indexes given and the records due, in one write of the file. */
    private void replaceEach(
            final Map<Integer, Entry> with, final boolean prune, final List<RecordDue> due) {
        final List<Entry> next = new ArrayList<>(entries);
        with.forEach(
                (at, entry) -> {
                    if (entry.state() == State.HELD
                            && (at >= entries.size() || entries.get(at).state() != State.HELD)) {
                        logHeld(entry);
                    }
                });
        with.forEach(next::set);
        final List<Entry> kept = prune ? OutboxRecovery.pruned(next, due) : List.copyOf(next);
        final List<RecordDue> marks = List.copyOf(due);
        disk.write(
                new Document(FORMAT, project, source, kept, earlier, marks, written),
                MOST,
                () -> {
                    final Set<String> left = new HashSet<>();
                    kept.forEach(entry -> left.add(entry.id()));
                    entries.stream()
                            .filter(entry -> !left.contains(entry.id()))
                            .forEach(entry -> live.remove(entry.id()));
                    entries = kept;
                    recordsDue = marks;
                });
    }

    // --- helpers

    private void open() {
        if (closed) {
            throw new IllegalStateException("The outbox is closed.");
        }
    }

    private void running() {
        open();
        if (!opened) {
            throw new IllegalStateException("The outbox is not open.");
        }
    }

    private Set<String> ids() {
        final Set<String> ids = new HashSet<>();
        entries.forEach(entry -> ids.add(entry.id()));
        earlier.forEach(each -> each.entries().forEach(entry -> ids.add(entry.id())));
        return ids;
    }

    private int at(final String id) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).id().equals(id)) {
                return i;
            }
        }
        throw new IllegalStateException("The outbox holds no command " + id + " to run.");
    }

    private int inFlight(final String id) {
        final int at = at(id);
        if (entries.get(at).state() != State.IN_FLIGHT) {
            throw new IllegalStateException("The command " + id + " was not begun.");
        }
        return at;
    }
}
