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
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.CommandGroup;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.EndedSave;
import org.fuin.porelo.planner.store.EndedSaves;
import org.fuin.porelo.planner.store.ForgeAnswer;
import org.fuin.porelo.planner.store.LogText;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.Written;
import org.fuin.porelo.planner.store.files.PrivateFiles;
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
final class CommandOutbox implements AutoCloseable, EndedSaves {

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
     * written, one of form 10 or earlier with no number, caller, reason or states on an ended
     * group, no class of an unexpected failure, and every command of a group waiting on each one
     * before it, one of form 11 or earlier with no stage's result among its commands, one of form
     * 12 or earlier with the plan's events it had due, one of form 13 or earlier with the story
     * whose run settles a command, one of form 14 or earlier with no issue made in a story on an
     * ended group, one of form 15 or earlier with no item by the create that made it, and one of
     * form 16 or earlier with no work rule on a command or an ended group.
     */
    static final int FORMAT = 17;

    /** The fixed id a Labels correction's command once had, before each had one of its own. */
    static final String LEGACY_LABELS_ID = "labels";

    /** The kind of a Labels correction's command in the file. */
    static final String LABELS_KIND = "labels";

    /** The kind of a stage's result of one issue in the file. */
    static final String RESULT_KIND = "result";

    /** The most bytes the file holds. */
    static final int MOST = 16 * 1024 * 1024;

    /** The room a queued group leaves free, so starting, ending and holding a command fit. */
    static final int RESERVE = 1024 * 1024;

    /**
     * The most tries a command keeps, its newest, so resends of one refused save, each with the
     * forge's answer, never use up the reserve.
     */
    static final int MOST_TRIES = 100;

    /** The most groups written whole the file keeps, the newest. */
    static final int MOST_WRITTEN = 1000;

    /**
     * The longest a command waits before the tracker is asked again: one that asked for more is
     * asked once a day, and tells its wait anew, so no wait is endless.
     */
    static final java.time.Duration MOST_WAIT = java.time.Duration.ofDays(1);

    /** The most characters a reason's subject holds. */
    static final int MOST_SUBJECT = 256;

    /** The most items a try names as matching what it may have written. */
    static final int MOST_MATCHES = 100;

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
     * @param thrown the class of a failure nobody foresaw, empty for any other reason
     */
    record Why(String name, String subject, String right, List<String> places, String thrown) {

        /** A class's name as the file keeps it. */
        private static final java.util.regex.Pattern CLASS =
                java.util.regex.Pattern.compile("[A-Za-z0-9_$]{0,128}");

        static final Why NONE = new Why("", "", "");

        /** Copies the places. */
        Why {
            places = List.copyOf(places);
        }

        /** A reason foreseen. */
        Why(
                final String name,
                final String subject,
                final String right,
                final List<String> places) {
            this(name, subject, right, places, "");
        }

        /** A reason without places. */
        Why(final String name, final String subject, final String right) {
            this(name, subject, right, List.of());
        }

        /**
         * Keeps a store's refusal as it can be told again; any other failure, a fault of the
         * planner's own among them, as NotOffered with its class. Its words, which may name a path
         * or what the save carried, stay in the log alone. A rate limit is kept as the Unreachable
         * it is, the kind the window knows.
         */
        static Why of(final Throwable cause) {
            final @Nullable Throwable unforeseen = unforeseen(cause);
            final String thrown = unforeseen == null ? "" : unforeseen.getClass().getSimpleName();
            if (!(cause instanceof StoreException refusal)
                    || refusal instanceof StoreException.Fault) {
                return kept("NotOffered", "", "", List.of(), thrown);
            }
            final @Nullable String right =
                    refusal instanceof StoreException.NoForgeAccess access ? access.right() : null;
            return kept(
                    refusal.getClass().getSimpleName(),
                    refusal.subject(),
                    right == null ? "" : right,
                    List.of(),
                    thrown);
        }

        /** A refusal as a run or a call told it, in the words the file may keep. */
        static Why of(final SaveFailure told) {
            final @Nullable String right = told.right();
            return kept(told.name(), told.subject(), right == null ? "" : right, List.of(), "");
        }

        /**
         * The reason the file keeps for a refusal: every reason written is made here, so none is
         * one the next start refuses with the whole file. A tracker that limits its calls or has
         * not answered its board yet is kept as Unreachable, the kind the window knows; any other
         * kind not known as NotOffered. What else cannot be kept is left out.
         */
        static Why kept(
                final String name,
                final String subject,
                final String right,
                final List<String> places,
                final String thrown) {
            final String kind =
                    switch (name) {
                        case "RateLimited", "Loading" -> "Unreachable";
                        default -> REASONS.contains(name) ? name : "NotOffered";
                    };
            final String by = CLASS.matcher(thrown).matches() ? thrown : "";
            final Why whole = new Why(kind, subject, right, places, by);
            if (whole.sound()) {
                return whole;
            }
            final Why placed = new Why(kind, "", "", places, by);
            if (placed.sound()) {
                return placed;
            }
            final Why bare = new Why(kind, "", "", List.of(), by);
            // An access refused at an address that cannot be kept is a login refused.
            return bare.sound() ? bare : new Why("CredentialRefused", "", "", List.of(), by);
        }

        /**
         * The failure nobody foresaw behind a refusal: the planner's own fault, or what broke a
         * save after a part of it stood; null for a refusal of the store, the tracker or a rule.
         */
        static @Nullable Throwable unforeseen(final Throwable cause) {
            return switch (cause) {
                case StoreException.Fault fault ->
                        fault.getCause() == null ? fault : fault.getCause();
                case StoreException.PartlySaved partly when partly.getCause() != null ->
                        unforeseen(partly.getCause());
                case StoreException foreseen -> null;
                case org.fuin.porelo.planner.core.Moves.Refused ruled -> null;
                case WorkRefusal refused -> null;
                case UnsupportedOperationException unoffered -> null;
                default -> cause;
            };
        }

        /** Whether it is one the file may keep: a known kind with bounded, shown words. */
        boolean sound() {
            if (!REASONS.contains(name)
                    || !places.isEmpty() && !name.equals("Changed")
                    || !CLASS.matcher(thrown).matches()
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
     * @param lookedUp whether the tracker's side looked an untold write up to the end
     * @param matches the items or comments it found that match an untold write, at most {@link
     *     #MOST_MATCHES}
     * @param outcomes how each command of one call that failed whole ended, by its id; empty for a
     *     try that ended its own command alone
     */
    record Try(
            Instant at,
            State result,
            Why why,
            Answer answer,
            Instant begun,
            boolean untold,
            boolean lookedUp,
            List<String> matches,
            Map<String, State> outcomes) {

        /** Copies the matches and the outcomes. */
        Try {
            matches = List.copyOf(matches);
            outcomes = Map.copyOf(outcomes);
        }

        /** A try that ended its own command alone and was not looked up. */
        Try(
                final Instant at,
                final State result,
                final Why why,
                final Answer answer,
                final Instant begun,
                final boolean untold) {
            this(at, result, why, answer, begun, untold, false, List.of(), Map.of());
        }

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
                    && (!untold || result == State.HELD)
                    && (untold || !lookedUp && matches.isEmpty())
                    && matches.size() <= MOST_MATCHES
                    && matches.stream().allMatch(OutboxFile::item)
                    && outcomes.keySet().stream().allMatch(OutboxFile::item);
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

    /** An answered entry's ordinal key in the text command's named values. */
    static final String ANSWERED = "answered:";

    /** Whether a text command's named values add an attachment's entry or take one out. */
    static final String ATTACHMENT = "attachment";

    /** The address the attachment's entry links, in the text command's named values. */
    static final String ATTACHMENT_ADDRESS = "attachment:address";

    /** The attachment's whole entry, in the text command's named values. */
    static final String ATTACHMENT_ENTRY = "attachment:entry";

    /** How many equal entries a removal leaves, in the text command's named values. */
    static final String ATTACHMENT_LEFT = "attachment:left";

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
     * @param values the named values: a stage's result, fields, a text's kind and title, a story's
     *     own words; for a write, the text each issue's {@code Plan} field is set to, by id, empty
     *     to clear it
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
     * @param settles whether whoever made its group settles it in a record of its own, as a story's
     *     run does: such a group is repaired there, never sent again by the owner account
     * @param caller the task whose call made its group, empty for the window's; a group resumed
     *     after a restart still names it on what it changes
     * @param tries the tries of its group that ended at it, oldest first
     * @param notBefore when a command waiting for the tracker's wait may be sent again, in UTC;
     *     {@link #NOW} for one that may be sent at once
     * @param before the state each item it moves stood in before it, by the item's id, read when it
     *     was begun; empty for one not begun, for one that moves nothing, for a run's that names no
     *     rule, and once a plan was told of its part of a group
     * @param window the window whose save queued its group, empty for an agent's or a run's
     * @param behind the earlier groups of the same window, pending when its group was queued, that
     *     write one of its group's items, in the order taken: its group is judged on the versions
     *     they left of those items
     * @param begun when its call to the store began, in UTC, written with the mark that it did;
     *     {@link #NOW} for a command not begun
     * @param needs the commands of its group before it that it cannot stand without, by id: one of
     *     them refused or held stops it, and no other does
     * @param rule the working state whose work rule the planner moves its issue on by, empty for a
     *     save the planner does not make itself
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
            boolean settles,
            String caller,
            List<Try> tries,
            Instant notBefore,
            Map<String, String> before,
            String window,
            List<String> behind,
            Instant begun,
            List<String> needs,
            String rule) {

        /** Copies the tries, keeping the newest {@link #MOST_TRIES} of a longer list. */
        Entry {
            tries =
                    List.copyOf(
                            tries.size() > MOST_TRIES
                                    ? tries.subList(tries.size() - MOST_TRIES, tries.size())
                                    : tries);
            before = Map.copyOf(before);
            behind = List.copyOf(behind);
            needs = List.copyOf(needs);
        }

        /** An entry queued by no window, not begun, that needs no other. */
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
                final boolean settles,
                final String caller,
                final List<Try> tries,
                final Instant notBefore,
                final Map<String, String> before) {
            this(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    tries, notBefore, before, "", List.of(), NOW, List.of(), "");
        }

        /** An entry that moved nothing yet. */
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
                final boolean settles,
                final String caller,
                final List<Try> tries,
                final Instant notBefore) {
            this(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    tries, notBefore, Map.of());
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
                final boolean settles,
                final String caller,
                final List<Try> tries) {
            this(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    tries, NOW);
        }

        /**
         * The entry in the state given, its wait for the tracker and its begin ended by any change
         * of state.
         */
        Entry to(final State next, final Why because) {
            return new Entry(
                    group,
                    id,
                    kind,
                    target,
                    judged,
                    changes,
                    next,
                    because,
                    resumed,
                    settles,
                    caller,
                    tries,
                    NOW,
                    before,
                    window,
                    behind,
                    next == State.IN_FLIGHT ? begun : NOW,
                    needs,
                    rule);
        }

        Entry resumed(final boolean again) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, again, settles, caller,
                    tries, notBefore, before, window, behind, begun, needs, rule);
        }

        Entry tried(final List<Try> all) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    all, notBefore, before, window, behind, begun, needs, rule);
        }

        /** The entry waiting, as it stands, until the time given. */
        Entry until(final Instant time) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    tries, time, before, window, behind, begun, needs, rule);
        }

        /** The entry with the states its items stood in before it. */
        Entry from(final Map<String, String> states) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    tries, notBefore, states, window, behind, begun, needs, rule);
        }

        /** The state it gives each item it moves, by the item's id. */
        Map<String, String> gives() {
            final Map<String, String> states = new HashMap<>(changes.storyStates());
            states.putAll(changes.issueStates());
            if (kind.equals(RESULT_KIND)) {
                states.putAll(ResultValues.gives(target, changes.values()));
            }
            return states;
        }

        /**
         * The entry queued by the window given, behind the earlier pending groups of that window
         * that write one of its group's items.
         */
        Entry queued(final String by, final List<String> after) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    tries, notBefore, before, by, after, begun, needs, rule);
        }

        /** The entry judged on the versions given, those it names no more kept as they were. */
        Entry judged(final Map<String, String> versions) {
            return new Entry(
                    group, id, kind, target, versions, changes, state, why, resumed, settles,
                    caller, tries, notBefore, before, window, behind, begun, needs, rule);
        }

        /** The entry begun at the time given. */
        Entry begun(final Instant time) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    tries, notBefore, before, window, behind, time, needs, rule);
        }

        /** The entry that cannot stand without the commands before it given. */
        Entry needing(final List<String> ids) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    tries, notBefore, before, window, behind, begun, ids, rule);
        }

        /** The entry of a save the planner makes itself, its issue moved under the rule given. */
        Entry under(final String named) {
            return new Entry(
                    group, id, kind, target, judged, changes, state, why, resumed, settles, caller,
                    tries, notBefore, before, window, behind, begun, needs, named);
        }

        /**
         * Whether a plan is told where its items came from by the states kept here: not for a run's
         * save, which its run tells, but for an issue the planner moves on by a work rule.
         */
        boolean tells() {
            return !settles || !rule.isEmpty();
        }

        /** Whether it waits to be sent or is being sent. */
        boolean goes() {
            return state == State.QUEUED || state == State.IN_FLIGHT;
        }

        /** Whether it was refused or is held. */
        boolean stopped() {
            return state == State.REFUSED || state == State.HELD;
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
     * @param written the groups of this source that ended and left the commands, oldest first, the
     *     newest {@link #MOST_WRITTEN} kept
     * @param ended the number of the newest group that ended, counted up by one for each and never
     *     taken back when a group kept makes room
     * @param parts what is known of the groups of this source that stand in part
     */
    record Document(
            int format,
            String project,
            Source source,
            List<Entry> entries,
            List<Earlier> earlier,
            List<RecordDue> recordsDue,
            List<Saved> written,
            long ended,
            List<Part> parts) {

        /** Copies the groups ended and those that stand in part. */
        Document {
            written = List.copyOf(written);
            parts = List.copyOf(parts);
        }
    }

    /**
     * What is known of a group while only a part of it stands, kept until it leaves the commands,
     * so a later write or a restart ends it as one that ended in one write.
     *
     * @param group the group's id
     * @param told the ids of its refused commands, and those held behind them, whose refusal its
     *     caller was told
     * @param made what its creates made, by the command's id
     * @param left the version its written part left of each item it wrote, by item id, kept for a
     *     window's group and only for an item whose version showed its write alone
     */
    record Part(String group, List<String> told, Map<String, Made> made, Map<String, String> left) {

        /** Copies the ids, what was made and the versions. */
        Part {
            told = List.copyOf(told);
            made = Map.copyOf(made);
            left = Map.copyOf(left);
        }

        /** Whether nothing is known of it. */
        boolean none() {
            return told.isEmpty() && made.isEmpty() && left.isEmpty();
        }
    }

    /**
     * What a create made.
     *
     * @param item the item's id
     * @param issues the ids of the issues made with it
     */
    record Made(String item, List<String> issues) {

        /** Copies the issues. */
        Made {
            issues = List.copyOf(issues);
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
     * @param note how the planner itself ended it, {@link Note#NONE} for a group written as it was
     *     sent
     * @param number its place among the groups of the project that ended, 0 for one kept by a form
     *     that gave none
     * @param caller the task whose call made it, empty for the window's
     * @param why why it was refused, its caller answered so; {@link Why#NONE} for one written
     * @param before the state each issue it moved stood in before it, by id
     * @param after the state each issue it moved stood in after it, by id
     * @param made the story of each issue it made in one, by the issue's id
     * @param refused the commands of a refused group that do not stand, as they were refused, so
     *     what it would have written can still be read
     * @param numbers the item each create of it that stands made, by the command's id
     * @param rules the working state whose work rule the planner moved each issue on by, by the
     *     issue's id; empty for a group the planner did not make itself
     */
    record Saved(
            String group,
            String window,
            Instant at,
            String revision,
            List<String> items,
            Map<String, String> left,
            Note note,
            long number,
            String caller,
            Why why,
            Map<String, String> before,
            Map<String, String> after,
            Map<String, String> made,
            List<Entry> refused,
            Map<String, String> numbers,
            Map<String, String> rules) {

        /** Copies the items, the versions, the states and the commands. */
        Saved {
            items = List.copyOf(items);
            left = Map.copyOf(left);
            before = Map.copyOf(before);
            after = Map.copyOf(after);
            made = Map.copyOf(made);
            refused = List.copyOf(refused);
            numbers = Map.copyOf(numbers);
            rules = Map.copyOf(rules);
        }

        /** A group written by the window, not numbered yet. */
        Saved(
                final String group,
                final String window,
                final Instant at,
                final String revision,
                final List<String> items,
                final Map<String, String> left,
                final Note note) {
            this(
                    group, window, at, revision, items, left, note, 0, "", Why.NONE, Map.of(),
                    Map.of(), Map.of(), List.of(), Map.of(), Map.of());
        }

        /** Whether the group was refused rather than written. */
        boolean stopped() {
            return !why.equals(Why.NONE);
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
                    : new Saved(
                            group, window, at, revision, items, Map.of(), note, number, caller, why,
                            before, after, made, refused, numbers, rules);
        }
    }

    /** How the planner itself ended a group kept written. */
    enum Note {
        /** Written as it was sent: nothing to tell. */
        NONE,
        /** Found written on a board read after its untold try. */
        FOUND,
        /** Sent again on its own after its untold try, and written. */
        RESENT,
        /** Held, and left on its own: the board showed it already, or a later save replaced it. */
        NEEDLESS,
        /** Written, but the tracker did not write the state of a story it moves an issue of. */
        STORY_LEFT
    }

    /**
     * The mark of a task's command that stands written and whose record on the tracker naming the
     * task is not written yet. It is set in the same write that marks the command done and removed
     * once its record was written, so a stop between the two leaves the record for the next start
     * and one written is never written again by the mark. Its group stays in the file while it is
     * kept.
     *
     * @param id the command's id
     * @param made the item a create made, empty for none
     * @param issues the issues made with that item
     */
    record RecordDue(String id, String made, List<String> issues) {

        /** Copies the issues. */
        RecordDue {
            issues = List.copyOf(issues);
        }

        /**
         * The mark of a command written with what a create made, if anything, or null for one no
         * task made.
         */
        static @Nullable RecordDue of(
                final Entry entry, final CommandOutcome.@Nullable Created created) {
            if (entry.caller().isEmpty()) {
                return null;
            }
            return created == null
                    ? new RecordDue(entry.id(), "", List.of())
                    : new RecordDue(entry.id(), created.item(), created.issues());
        }

        /** What a create made, or null for none. */
        CommandOutcome.@Nullable Created created() {
            return made.isEmpty() ? null : new CommandOutcome.Created(made, issues);
        }
    }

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
     * @param thrown the class of the failure nobody foresaw that stopped it, empty for any other
     * @param partly whether a part of it stands and the rest waits for the tracker
     */
    record Told(
            String id,
            String kind,
            String target,
            State state,
            @Nullable SaveFailure why,
            List<String> places,
            Changes changes,
            Map<String, String> judged,
            String thrown,
            boolean partly) {

        /** Copies the versions. */
        Told {
            judged = Map.copyOf(judged);
        }

        /** A command no unforeseen failure stopped. */
        Told(
                final String id,
                final String kind,
                final String target,
                final State state,
                final @Nullable SaveFailure why,
                final List<String> places,
                final Changes changes,
                final Map<String, String> judged) {
            this(id, kind, target, state, why, places, changes, judged, "", false);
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
     * @param settles whether whoever made it settles it in a record of its own
     * @param tries every try of it kept, oldest first
     */
    record Group(
            Source source,
            String id,
            List<Told> commands,
            boolean earlier,
            boolean settles,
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
                final boolean settles) {
            this(source, id, commands, earlier, settles, List.of());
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

    /** The groups of this source that ended and left the commands, oldest first. */
    private List<Saved> written = List.of();

    /** The number of the newest group that ended. */
    private long ended;

    /** What is known of the groups of this source that stand in part. */
    private List<Part> parts = List.of();

    private final Map<String, Command> live = new HashMap<>();

    /** The groups the planner sends again on its own after an untold try, while they run. */
    private final Set<String> resentUntold = new HashSet<>();

    private boolean opened;
    private boolean closed;

    /** The commands of tasks' groups whose record was due at the open, not handed on yet. */
    private List<Unnamed> unnamed = List.of();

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
                            entry.settles(),
                            entry.caller(),
                            entry.tries(),
                            entry.notBefore(),
                            entry.before(),
                            entry.window(),
                            entry.behind(),
                            entry.begun(),
                            entry.needs(),
                            entry.rule()));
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
        now = OutboxRecovery.settledAtOpen(now, board, settled, clock, untoldWait);
        // Each record due from before the stop, then each of a command found standing now.
        final Map<String, RecordDue> marks = new LinkedHashMap<>();
        due.forEach(mark -> marks.put(mark.id(), mark));
        final List<Unnamed> found = new ArrayList<>();
        for (final Entry entry : now) {
            if (settled.get(entry.id()) == State.DONE) {
                final @Nullable RecordDue standing = RecordDue.of(entry, null);
                if (standing != null) {
                    marks.putIfAbsent(entry.id(), standing);
                }
            }
            final RecordDue mark = marks.get(entry.id());
            if (mark != null) {
                found.add(new Unnamed(entry.caller(), command(entry), mark.created()));
            }
        }
        final List<RecordDue> nextDue = List.copyOf(marks.values());
        final long numbered = read == null ? 0 : read.ended();
        // A group found wholly written leaves the commands kept written, as one that ended in a
        // run does, so its state is never told as a save that does not exist.
        final List<Part> known =
                read == null || !read.source().equals(source) ? List.of() : read.parts();
        final Ending ending = leaving(now, nextDue, saved, numbered, known, Map.of(), null);
        final List<Entry> stay = OutboxRecovery.pruned(ending.without(now), nextDue);
        final Document next =
                new Document(
                        FORMAT,
                        project,
                        source,
                        stay,
                        OutboxRecovery.prunedKept(kept),
                        nextDue,
                        newest(ending.written(), needed(stay)),
                        ending.ended(),
                        standing(known, stay));
        if (read == null
                ? !next.entries().isEmpty() || !next.earlier().isEmpty()
                : !next.equals(read)) {
            disk.write(next, MOST, () -> {});
        }
        entries = next.entries();
        earlier = next.earlier();
        recordsDue = next.recordsDue();
        written = next.written();
        ended = next.ended();
        parts = next.parts();
        // Those of another source are kept no more, which is not the same as never come.
        went(
                read != null && !read.source().equals(source) ? read.written() : ending.written(),
                written);
        unnamed = List.copyOf(found);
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
        final List<Entry> next = new ArrayList<>(entries);
        next.addAll(entries(group, held));
        // The groups ended are the first to give way, oldest first, so a save always fits.
        final Document document = fitted(next, recordsDue, written, ended);
        if (worst(document) > MOST - RESERVE) {
            throw disk.unavailable("The outbox has no room for this save.");
        }
        final List<Saved> kept = document.written();
        disk.writeCall(
                document,
                MOST,
                () -> {
                    entries = List.copyOf(next);
                    went(written, kept);
                    written = List.copyOf(kept);
                    parts = document.parts();
                    group.commands().forEach(command -> live.put(command.id(), command));
                });
    }

    /** The entries of a group to be queued, every command waiting, none of an id held already. */
    private List<Entry> entries(final CommandGroup group, final Set<String> held) {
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
                            group.settles(),
                            group.caller()));
        }
        final List<String> behind = behind(group.window(), added);
        final Map<String, List<String>> needs = OutboxStates.needs(group);
        return added.stream()
                .map(
                        entry ->
                                entry.queued(group.window(), behind)
                                        .needing(needs.getOrDefault(entry.id(), List.of()))
                                        .under(
                                                entry.gives().containsKey(entry.target())
                                                        ? group.rules()
                                                                .getOrDefault(entry.target(), "")
                                                        : ""))
                .toList();
    }

    /**
     * The document of the entries given with as many of the groups ended as leave the reserve free:
     * the oldest give way first, and never one a group still waiting is judged behind, since
     * without it that group would be refused for its own caller's earlier change.
     */
    private Document fitted(
            final List<Entry> next,
            final List<RecordDue> due,
            final List<Saved> kept,
            final long number) {
        return fitted(next, due, kept, number, standing(parts, next));
    }

    /** As {@link #fitted(List, List, List, long)}, with what is known of those in part. */
    private Document fitted(
            final List<Entry> next,
            final List<RecordDue> due,
            final List<Saved> kept,
            final long number,
            final List<Part> known) {
        final Set<String> needed = needed(next);
        final List<Saved> keep = new ArrayList<>(newest(kept, needed));
        Document document =
                new Document(FORMAT, project, source, next, earlier, due, keep, number, known);
        int over = worst(document) - (MOST - RESERVE);
        while (over > 0) {
            // As many at once as make the room by their own size, measured again after.
            int freed = 0;
            boolean any = false;
            for (final java.util.Iterator<Saved> each = keep.iterator();
                    each.hasNext() && freed < over; ) {
                final Saved saved = each.next();
                if (!needed.contains(saved.group())) {
                    each.remove();
                    any = true;
                    freed += OutboxFile.size(saved);
                }
            }
            document =
                    new Document(FORMAT, project, source, next, earlier, due, keep, number, known);
            if (!any) {
                return document;
            }
            over = worst(document) - (MOST - RESERVE);
        }
        return document;
    }

    /**
     * The groups ended, at most {@link #MOST_WRITTEN}: the oldest give way first, and those a group
     * still waiting is judged behind only once no other is left.
     */
    private static List<Saved> newest(final List<Saved> kept, final Set<String> needed) {
        int over = kept.size() - MOST_WRITTEN;
        if (over <= 0) {
            return kept;
        }
        final List<Saved> stay = new ArrayList<>(kept.size());
        for (int at = 0; at < kept.size(); at++) {
            final Saved each = kept.get(at);
            // The newest always stays: it is the one that just ended.
            if (over > 0 && at < kept.size() - 1 && !needed.contains(each.group())) {
                over--;
            } else {
                stay.add(each);
            }
        }
        return over > 0 ? stay.subList(over, stay.size()) : stay;
    }

    /**
     * What is known of the groups that still stand in part among the commands given: a refusal told
     * only while its command stays refused, and what was made or left only by commands that stand.
     */
    private static List<Part> standing(final List<Part> known, final List<Entry> list) {
        if (known.isEmpty()) {
            return known;
        }
        final Map<String, List<Entry>> groups = groups(list);
        final List<Part> stand = new ArrayList<>();
        for (final Part part : known) {
            final List<Entry> of = groups.getOrDefault(part.group(), List.of());
            if (of.stream().allMatch(e -> e.state() == State.DONE) || ofRun(of.getFirst())) {
                continue;
            }
            final Set<String> stopped = new HashSet<>();
            final Set<String> done = new HashSet<>();
            final Set<String> wrote = new HashSet<>();
            for (final Entry entry : of) {
                if (entry.stopped()) {
                    stopped.add(entry.id());
                } else if (entry.state() == State.DONE) {
                    done.add(entry.id());
                    wrote.add(entry.target());
                }
            }
            final Map<String, Made> made = new LinkedHashMap<>(part.made());
            made.keySet().retainAll(done);
            final Map<String, String> left = new LinkedHashMap<>(part.left());
            left.keySet().retainAll(wrote);
            final Part now =
                    new Part(
                            part.group(),
                            part.told().stream().filter(stopped::contains).toList(),
                            made,
                            of.getFirst().window().isEmpty() ? Map.of() : left);
            if (!now.none()) {
                stand.add(now);
            }
        }
        return List.copyOf(stand);
    }

    /** What is known of a group that stands in part, or nothing. */
    private static Part part(final List<Part> known, final String group) {
        return known.stream()
                .filter(each -> each.group().equals(group))
                .findFirst()
                .orElseGet(() -> new Part(group, List.of(), Map.of(), Map.of()));
    }

    /** The parts given with one put in the place of what was known of its group. */
    private static List<Part> with(final List<Part> known, final Part part) {
        final List<Part> all = new ArrayList<>(known);
        all.removeIf(each -> each.group().equals(part.group()));
        all.add(part);
        return all;
    }

    private static Map<String, List<Entry>> groups(final List<Entry> list) {
        final Map<String, List<Entry>> groups = new LinkedHashMap<>();
        list.forEach(e -> groups.computeIfAbsent(e.group(), id -> new ArrayList<>()).add(e));
        return groups;
    }

    /** Whether a command is a story's run's, which tells by itself how its group ended. */
    private static boolean ofRun(final Entry entry) {
        return entry.settles() && entry.window().isEmpty() && entry.caller().isEmpty();
    }

    /** The groups those still waiting or under way are judged behind. */
    private static Set<String> needed(final List<Entry> list) {
        final Set<String> needed = new HashSet<>();
        list.stream().filter(Entry::goes).forEach(e -> needed.addAll(e.behind()));
        return needed;
    }

    /**
     * The groups kept as ended with the number of the newest.
     *
     * @param written the groups ended
     * @param ended the number of the newest
     * @param refused the ids of those that end refused now, whose commands leave the file
     * @param told the ids of those that stay, whose moves that stand are told now
     */
    private record Ending(List<Saved> written, long ended, Set<String> refused, Set<String> told) {

        /**
         * The commands given without those of the groups that end refused; what is told now is kept
         * with no states, so it is never told again.
         */
        List<Entry> without(final List<Entry> list) {
            return refused.isEmpty() && told.isEmpty()
                    ? list
                    : list.stream()
                            .filter(e -> !refused.contains(e.group()))
                            .map(e -> told.contains(e.group()) ? e.from(Map.of()) : e)
                            .toList();
        }
    }

    /**
     * What a group written whole left, told with the write that ends it.
     *
     * @param group the group's id
     * @param revision the board's revision after it, empty when none was read
     * @param left the version it left of each item it wrote whose version showed its write alone
     * @param storyLeft whether the tracker did not write the state of a story it moves so
     */
    record Left(String group, String revision, Map<String, String> left, boolean storyLeft) {

        /** What a group left that moves no story with its issues. */
        Left(final String group, final String revision, final Map<String, String> left) {
            this(group, revision, left, false);
        }
    }

    /**
     * Keeps each group every command of which now stands as ended, in the same write that ends it,
     * so there is no moment in which a save the outbox took is told as one it never had. One whose
     * rest now stands beside commands whose refusal its caller was told ends refused.
     *
     * @param next the commands as they are to stand
     * @param due the records due then
     * @param kept the groups ended so far
     * @param number the number of the newest of them
     * @param known what is known of the groups that stood in part before
     * @param created what each create of this write made, by its command's id
     * @param left what the group this write ends left, or null when it is not known yet
     */
    private Ending leaving(
            final List<Entry> next,
            final List<RecordDue> due,
            final List<Saved> kept,
            final long number,
            final List<Part> known,
            final Map<String, CommandOutcome.Created> created,
            final @Nullable Left left) {
        final Map<String, List<Entry>> groups = groups(next);
        final Set<String> refused = new HashSet<>();
        final Set<String> tells = new HashSet<>();
        final Set<String> needed = needed(next);
        final List<Saved> all = new ArrayList<>(kept);
        long count = number;
        for (final Map.Entry<String, List<Entry>> each : groups.entrySet()) {
            final List<Entry> of = each.getValue();
            final Entry first = of.getFirst();
            if (all.stream().anyMatch(saved -> saved.group().equals(each.getKey()))) {
                continue;
            }
            final Part part = part(known, each.getKey());
            final boolean told = left != null && left.group().equals(each.getKey());
            final Map<String, String> versions = new HashMap<>(part.left());
            if (told) {
                versions.putAll(java.util.Objects.requireNonNull(left).left());
            }
            final Map<String, Made> made = new HashMap<>(part.made());
            created.forEach((id, one) -> made.put(id, new Made(one.item(), one.issues())));
            if (of.stream().anyMatch(e -> e.state() != State.DONE)) {
                // A run's own save that stands in part is its run's to settle.
                if ((!ofRun(first) || first.kind().equals(RESULT_KIND))
                        && toldWhole(of, part.told(), due)) {
                    all.add(
                            refusal(
                                    of,
                                    told ? java.util.Objects.requireNonNull(left).revision() : "",
                                    made,
                                    versions,
                                    ++count));
                    refused.add(each.getKey());
                } else {
                    final @Nullable Saved stands = standingPart(of, count + 1);
                    if (stands != null) {
                        all.add(stands);
                        count++;
                        tells.add(each.getKey());
                    }
                }
                continue;
            }
            final Set<String> items = items(of, made);
            versions.keySet().retainAll(items);
            final Moved moved = Moved.by(of);
            all.add(
                    new Saved(
                            each.getKey(),
                            first.window(),
                            clock.instant(),
                            told ? java.util.Objects.requireNonNull(left).revision() : "",
                            List.copyOf(items),
                            needed.contains(each.getKey()) || !first.window().isEmpty()
                                    ? versions
                                    : Map.of(),
                            told && java.util.Objects.requireNonNull(left).storyLeft()
                                    ? Note.STORY_LEFT
                                    : resentUntold.contains(each.getKey())
                                            ? Note.RESENT
                                            : Note.NONE,
                            ++count,
                            first.caller(),
                            Why.NONE,
                            moved.before(),
                            moved.after(),
                            madeInStories(of, made),
                            List.of(),
                            numbers(of, made),
                            moved.rules()));
        }
        return new Ending(List.copyOf(all), count, refused, tells);
    }

    /**
     * As {@link #leaving}, for a write that stops a command: every group stays, and of one that did
     * not stand whole the moves that stand are told.
     */
    private Ending stopping(final List<Entry> next) {
        final List<Saved> all = new ArrayList<>(written);
        final Set<String> tells = new HashSet<>();
        long count = ended;
        for (final Map.Entry<String, List<Entry>> each : groups(next).entrySet()) {
            if (each.getValue().stream().noneMatch(Entry::stopped)) {
                continue;
            }
            final @Nullable Saved stands = standingPart(each.getValue(), count + 1);
            if (stands != null) {
                all.add(stands);
                count++;
                tells.add(each.getKey());
            }
        }
        return new Ending(List.copyOf(all), count, Set.of(), tells);
    }

    /**
     * The moves that stand of a group of a run that did not stand whole, as an ended save of their
     * own, so the plan learns of them though the run settles the rest. It is named by its number
     * too, since the run may send the rest again under the group's id.
     *
     * @param of the group's commands
     * @param number the number it takes
     * @return the save, or null where nothing of the group is to be told, or some of it is sent
     */
    private @Nullable Saved standingPart(final List<Entry> of, final long number) {
        if (of.stream().anyMatch(Entry::goes)) {
            return null;
        }
        final List<Entry> stand =
                of.stream()
                        .filter(
                                e ->
                                        e.settles()
                                                && e.state() == State.DONE
                                                && !e.before().isEmpty())
                        .toList();
        if (stand.isEmpty()) {
            return null;
        }
        final Moved moved = Moved.by(stand);
        final Entry first = stand.getFirst();
        return new Saved(
                first.group() + "/" + number,
                "",
                clock.instant(),
                "",
                List.copyOf(items(stand, Map.of())),
                Map.of(),
                Note.NONE,
                number,
                first.caller(),
                Why.NONE,
                moved.before(),
                moved.after(),
                Map.of(),
                List.of(),
                Map.of(),
                moved.rules());
    }

    /** The items the commands given wrote, what a create made in the place of its target. */
    private static Set<String> items(final List<Entry> of, final Map<String, Made> made) {
        final Set<String> items = new java.util.LinkedHashSet<>();
        for (final Entry entry : of) {
            final @Nullable Made one = made.get(entry.id());
            if (one == null) {
                items.add(entry.target());
            } else {
                items.add(one.item());
                items.addAll(one.issues());
            }
        }
        return items;
    }

    /** The story of each issue the commands given made in one, by the issue's id. */
    private static Map<String, String> madeInStories(
            final List<Entry> of, final Map<String, Made> made) {
        final Map<String, String> stories = new HashMap<>();
        for (final Entry entry : of) {
            final @Nullable Made one = made.get(entry.id());
            if (one != null
                    && entry.kind().equals("createIssue")
                    && entry.changes().issues().size() == 1) {
                final @Nullable String story =
                        entry.changes().issues().getFirst().set().get("story");
                if (story != null) {
                    stories.put(one.item(), story);
                }
            }
        }
        return stories;
    }

    /** The item each create of the commands given made, by the command's id. */
    private static Map<String, String> numbers(final List<Entry> of, final Map<String, Made> made) {
        final Map<String, String> numbers = new HashMap<>();
        for (final Entry entry : of) {
            final @Nullable Made one = made.get(entry.id());
            if (one != null) {
                numbers.put(entry.id(), one.item());
            }
        }
        return numbers;
    }

    /**
     * What each create of a held group made, those the board was found to show among them: they
     * made the items found that no command of the group names, given in the order of the commands.
     */
    private Map<String, Made> madeAsFound(
            final List<Entry> of, final List<String> items, final Note note) {
        final Map<String, Made> made = new HashMap<>(part(parts, of.getFirst().group()).made());
        final List<Entry> open =
                of.stream()
                        .filter(e -> HeldSaveLines.makes(e.kind()) && !made.containsKey(e.id()))
                        .toList();
        // A new idea makes its story and any number of issues, so only issues are told apart.
        if (note == Note.FOUND && open.stream().allMatch(e -> e.kind().equals("createIssue"))) {
            final Set<String> named = new HashSet<>(items(of, made));
            final List<String> found = items.stream().filter(i -> !named.contains(i)).toList();
            if (found.size() == open.size()) {
                for (int at = 0; at < found.size(); at++) {
                    made.put(open.get(at).id(), new Made(found.get(at), List.of()));
                }
            }
        }
        return made;
    }

    /**
     * Whether a group has nothing left to send or to record and its caller was told of every
     * command of it that does not stand, none of which may stand.
     */
    private static boolean toldWhole(
            final List<Entry> of,
            final java.util.Collection<String> told,
            final List<RecordDue> due) {
        final Set<String> ids = new HashSet<>();
        of.forEach(e -> ids.add(e.id()));
        return of.stream().anyMatch(e -> e.state() == State.REFUSED)
                && of.stream()
                        .allMatch(
                                e ->
                                        e.state() == State.DONE
                                                || surelyUnwritten(e) && told.contains(e.id()))
                && due.stream().noneMatch(mark -> ids.contains(mark.id()));
    }

    /** Whether a command was refused, or held behind one that was, with nothing of it written. */
    private static boolean surelyUnwritten(final Entry entry) {
        return entry.stopped()
                && !entry.resumed()
                && (entry.state() == State.REFUSED || entry.tries().isEmpty());
    }

    /**
     * The state each item of commands that stand stood in before them and was left in by them, with
     * the work rule the planner moved it by, where it did.
     */
    private record Moved(
            Map<String, String> before, Map<String, String> after, Map<String, String> rules) {

        static Moved by(final List<Entry> stand) {
            final Map<String, String> before = new HashMap<>();
            final Map<String, String> after = new HashMap<>();
            final Map<String, String> rules = new HashMap<>();
            for (final Entry entry : stand) {
                final Map<String, String> gives = entry.gives();
                entry.before()
                        .forEach(
                                (item, state) -> {
                                    before.putIfAbsent(item, state);
                                    after.put(
                                            item,
                                            java.util.Objects.requireNonNull(gives.get(item)));
                                    if (!entry.rule().isEmpty()) {
                                        rules.put(item, entry.rule());
                                    }
                                });
            }
            return new Moved(before, after, rules);
        }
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
     * version of, as one not written or not read after its write, keeps the version it was judged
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
            // One refused or held in part left what its written part left.
            left.putAll(part(parts, earlier).left());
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
        final @Nullable Saved known = saved(group).orElse(null);
        final Set<String> needed = needed(entries);
        final List<String> wrote =
                known != null && !known.items().isEmpty()
                        ? known.items()
                        : List.copyOf(new java.util.LinkedHashSet<>(items));
        final Map<String, String> versions = new LinkedHashMap<>(left);
        versions.keySet().retainAll(new HashSet<>(wrote));
        ended(
                new Saved(
                        group,
                        window,
                        clock.instant(),
                        revision,
                        wrote,
                        needed.contains(group) || !window.isEmpty() ? versions : Map.of(),
                        known != null && known.note() == Note.STORY_LEFT
                                ? Note.STORY_LEFT
                                : resentUntold.contains(group) ? Note.RESENT : Note.NONE,
                        known == null ? ended + 1 : known.number(),
                        known == null ? "" : known.caller(),
                        Why.NONE,
                        known == null ? Map.of() : known.before(),
                        known == null ? Map.of() : known.after(),
                        known == null ? Map.of() : known.made(),
                        List.of(),
                        known == null ? Map.of() : known.numbers(),
                        known == null ? Map.of() : known.rules()),
                entries,
                recordsDue);
    }

    /**
     * Keeps a save written on the call that the store stopped part way as refused, with its reason
     * and the items of which a write stands: its caller was answered, so nothing of it is held.
     *
     * @param group the save's id
     * @param revision the board's revision after it, empty when none was read
     * @param items the items of which a write stands, each once, in order
     * @param why why the store stopped it
     */
    synchronized void keepStopped(
            final String group, final String revision, final List<String> items, final Why why) {
        running();
        ended(
                new Saved(
                        group,
                        "",
                        clock.instant(),
                        revision,
                        List.copyOf(new java.util.LinkedHashSet<>(items)),
                        Map.of(),
                        Note.NONE,
                        ended + 1,
                        "",
                        why,
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        Map.of(),
                        Map.of()),
                entries,
                recordsDue);
    }

    /**
     * Ends a group refused before anything uncertain was written whose caller is answered so: it
     * leaves the commands, nothing of it is held, and its reason and what it would have written can
     * be read as long as it is kept. One with a command waiting, begun, held as it may stand, or
     * with a record still due stays, and leaves by itself once that ended, as its caller was told
     * of those refused now.
     *
     * @param group the group's id
     * @param revision the board's revision after it, empty when none was read
     * @param left the version its written part left of each item whose version showed it alone
     * @return whether it left
     */
    synchronized boolean refusedFor(
            final String group, final String revision, final Map<String, String> left) {
        running();
        final List<Entry> of = entries.stream().filter(e -> e.group().equals(group)).toList();
        final List<String> told =
                of.stream().filter(CommandOutbox::surelyUnwritten).map(Entry::id).toList();
        final Part known = part(parts, group);
        final Map<String, String> versions = new HashMap<>(known.left());
        versions.putAll(left);
        if (!toldWhole(of, told, recordsDue)) {
            kept(new Part(group, told, known.made(), versions));
            return false;
        }
        ended(
                refusal(of, revision, known.made(), versions, ended + 1),
                entries.stream().filter(e -> !e.group().equals(group)).toList(),
                recordsDue);
        return true;
    }

    /**
     * Keeps what the written part of a group that stays left, read after its write, so a group
     * queued behind it is judged on it.
     *
     * @param group the group's id
     * @param left the version left of each item whose version showed the group's write alone
     */
    synchronized void leftInPart(final String group, final Map<String, String> left) {
        running();
        final Part known = part(parts, group);
        final Map<String, String> versions = new HashMap<>(known.left());
        versions.putAll(left);
        kept(new Part(group, known.told(), known.made(), versions));
    }

    /** Writes what is known of a group that stands in part, if that is more than the file holds. */
    private void kept(final Part part) {
        final List<Part> next = standing(with(parts, part), entries);
        if (Set.copyOf(next).equals(Set.copyOf(parts))) {
            return;
        }
        disk.write(
                new Document(
                        FORMAT,
                        project,
                        source,
                        entries,
                        earlier,
                        recordsDue,
                        written,
                        ended,
                        next),
                MOST,
                () -> parts = next);
    }

    /** Keeps a group as ended beside the commands and marks given, in one write of the file. */
    private void ended(final Saved saved, final List<Entry> next, final List<RecordDue> due) {
        final Set<String> needed = needed(next);
        final List<Saved> all = new ArrayList<>();
        for (final Saved each : written) {
            if (!each.group().equals(saved.group())) {
                all.add(
                        needed.contains(each.group()) || !each.window().isEmpty()
                                ? each
                                : each.forgotten());
            }
        }
        all.add(saved);
        final long number = Math.max(ended, saved.number());
        Document document = fitted(next, due, all, number);
        if (document.written().stream().noneMatch(each -> each.group().equals(saved.group()))) {
            // The save that just ended is kept whatever gave way for it.
            final List<Saved> with = new ArrayList<>(document.written());
            with.add(saved);
            document =
                    new Document(
                            FORMAT,
                            project,
                            source,
                            next,
                            earlier,
                            due,
                            with,
                            number,
                            document.parts());
        }
        final List<Saved> settled = document.written();
        final List<Part> stand = document.parts();
        final Set<String> left = new HashSet<>();
        next.forEach(e -> left.add(e.id()));
        disk.write(
                document,
                MOST,
                () -> {
                    live.keySet()
                            .removeIf(
                                    id ->
                                            !left.contains(id)
                                                    && entries.stream()
                                                            .anyMatch(e -> e.id().equals(id)));
                    entries = List.copyOf(next);
                    recordsDue = List.copyOf(due);
                    ended = number;
                    parts = stand;
                    went(all, settled);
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

    @Override
    public synchronized Since since(final long after) {
        final List<EndedSave> saves = new ArrayList<>();
        final Set<String> over = new HashSet<>();
        for (final Saved saved : written) {
            over.add(saved.group());
            if (saved.number() > after) {
                saves.add(
                        new EndedSave(
                                saved.number(),
                                saved.group(),
                                saved.caller(),
                                saved.at(),
                                saved.before(),
                                saved.after(),
                                saved.made(),
                                saved.rules()));
            }
        }
        saves.sort(java.util.Comparator.comparingLong(EndedSave::number));
        final Set<String> open = new HashSet<>();
        final Map<String, String> standing = new HashMap<>();
        for (final Entry entry : entries) {
            if (entry.goes()) {
                open.addAll(entry.gives().keySet());
            } else if (!entry.settles()
                    && !over.contains(entry.group())
                    && (entry.state() == State.DONE
                            || entry.state() == State.HELD
                                    && (entry.resumed() || !entry.tries().isEmpty()))) {
                standing.putAll(entry.gives());
            }
        }
        // Every number is given once, so any after the one read that no kept save has is lost, be
        // it older than all of them or between two, where one was kept longer for a later save.
        final boolean lost = saves.size() < ended - after;
        return new Since(saves, ended, lost, open, standing);
    }

    @Override
    public synchronized long newest() {
        return ended;
    }

    @Override
    public synchronized void past(final long number) {
        // Kept with the next save that ends, the first to need it.
        ended = Math.max(ended, number);
    }

    /**
     * The group of this source kept as ended, written whole or refused, if the outbox keeps it
     * still.
     *
     * @param group the group's id
     * @return the group as kept
     */
    synchronized java.util.Optional<Saved> saved(final String group) {
        return written.stream().filter(saved -> saved.group().equals(group)).findFirst();
    }

    /**
     * Tells what the outbox holds of a group, of this source or kept from another.
     *
     * @param group the group's id
     * @return that it is written, that it waits while any of it is still to be sent or under way,
     *     or untold once it ended not written whole; null when nothing of it is here
     */
    synchronized org.fuin.porelo.planner.store.CommandQueue.@Nullable Known known(
            final String group) {
        final java.util.Optional<Saved> saved = saved(group);
        if (saved.isPresent()) {
            if (saved.get().stopped()) {
                // Ended refused: what of it stands is told by no name of an item.
                return new org.fuin.porelo.planner.store.CommandQueue.Known.Untold();
            }
            return new org.fuin.porelo.planner.store.CommandQueue.Known.Written(
                    saved.get().items());
        }
        final List<Entry> of = entries.stream().filter(e -> e.group().equals(group)).toList();
        if (of.isEmpty()
                && earlier.stream()
                        .flatMap(each -> each.entries().stream())
                        .noneMatch(entry -> entry.group().equals(group))) {
            return null;
        }
        if (of.stream().anyMatch(e -> e.state() == State.QUEUED || e.state() == State.IN_FLIGHT)) {
            return new org.fuin.porelo.planner.store.CommandQueue.Known.Waiting();
        }
        return new org.fuin.porelo.planner.store.CommandQueue.Known.Untold(
                of.stream().filter(e -> e.state() == State.DONE).map(Entry::target).toList(),
                of.stream()
                        .filter(e -> e.state() != State.DONE && e.why().name().equals("Changed"))
                        .collect(
                                java.util.stream.Collectors.toMap(
                                        Entry::target, e -> e.why().places(), (one, two) -> one)));
    }

    /** A command still to be sent. */
    static final org.fuin.porelo.planner.store.CommandFate WAITS =
            new org.fuin.porelo.planner.store.CommandFate(
                    org.fuin.porelo.planner.store.CommandFate.State.WAITS, "", "");

    /**
     * Tells what became of each command of a group of this source, waiting, refused, held or kept
     * as ended.
     *
     * @param group the group's id
     * @param commands the ids of the group's commands
     * @return by id what is known, none for a command given up while it may stand; empty when
     *     nothing of the group is kept
     */
    synchronized Map<String, org.fuin.porelo.planner.store.CommandFate> fates(
            final String group, final List<String> commands) {
        final Map<String, org.fuin.porelo.planner.store.CommandFate> fates = new HashMap<>();
        final Saved saved = saved(group).orElse(null);
        if (saved != null) {
            if (saved.stopped() && saved.refused().isEmpty()) {
                // Stopped on the call: which of its commands stand was not kept.
                return fates;
            }
            // Kept as ended: it names those that do not stand, and every other command of it does.
            commands.forEach(
                    id ->
                            fates.put(
                                    id,
                                    new org.fuin.porelo.planner.store.CommandFate(
                                            org.fuin.porelo.planner.store.CommandFate.State.STANDS,
                                            saved.numbers().getOrDefault(id, ""),
                                            "")));
            for (final Entry entry : saved.refused()) {
                if (surelyUnwritten(entry)) {
                    fates.put(entry.id(), fate(entry, Map.of()));
                } else {
                    // Given up while it may stand: nobody sends it, and only the tracker can tell.
                    fates.remove(entry.id());
                }
            }
            return fates;
        }
        final Map<String, Made> made = part(parts, group).made();
        entries.stream()
                .filter(entry -> entry.group().equals(group))
                .forEach(entry -> fates.put(entry.id(), fate(entry, made)));
        return fates;
    }

    private org.fuin.porelo.planner.store.CommandFate fate(
            final Entry entry, final Map<String, Made> made) {
        if (entry.goes()) {
            return WAITS;
        }
        final Made one = made.get(entry.id());
        final Instant now = clock.instant();
        final org.fuin.porelo.planner.store.CommandFate.State state;
        if (entry.state() == State.DONE) {
            state = org.fuin.porelo.planner.store.CommandFate.State.STANDS;
        } else if (surelyUnwritten(entry)) {
            state = org.fuin.porelo.planner.store.CommandFate.State.REFUSED;
        } else if (entry.tries().stream()
                .filter(UnknownOutcomes::untold)
                .anyMatch(each -> now.isBefore(each.at().plus(untoldWait)))) {
            state = org.fuin.porelo.planner.store.CommandFate.State.UNSEEN;
        } else {
            state = org.fuin.porelo.planner.store.CommandFate.State.HELD;
        }
        return new org.fuin.porelo.planner.store.CommandFate(
                state,
                one == null ? "" : one.item(),
                entry.why().equals(Why.NONE)
                        ? ""
                        : HeldReasons.of(
                                entry.why().name(), entry.why().subject(), entry.why().thrown()));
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
     * Marks several commands of one group begun in one write of the file, each with the states its
     * items stand in before it, as {@link #begin(List)} does: a stop after the write still knows
     * where each came from.
     *
     * @param ids the commands' ids, in their group's order
     * @param before by a command's id the state of each item it moves, by the item's id; a command
     *     not named moves nothing anyone is told of
     * @throws IllegalStateException as {@link #begin(List)} does
     */
    synchronized void begin(final List<String> ids, final Map<String, Map<String, String>> before) {
        running();
        final Set<String> together = new HashSet<>(ids);
        final Instant now = clock.instant();
        final Map<Integer, Entry> begun = new LinkedHashMap<>();
        for (final String id : ids) {
            final int at = at(id);
            final Entry entry = entries.get(at);
            if (entry.state() != State.QUEUED) {
                throw new IllegalStateException("The command " + id + " is not waiting.");
            }
            if (entry.waits() && entry.notBefore().isAfter(now)) {
                throw new IllegalStateException(
                        "The command " + id + " waits for the tracker until " + entry.notBefore());
            }
            for (int ahead = at - 1;
                    ahead >= 0 && entries.get(ahead).group().equals(entry.group());
                    ahead--) {
                final Entry earlier = entries.get(ahead);
                if (entry.needs().contains(earlier.id())
                        && earlier.state() != State.DONE
                        && !together.contains(earlier.id())) {
                    throw new IllegalStateException(
                            "The command " + id + " waits on one before it in its group.");
                }
            }
            begun.put(
                    at,
                    entry.to(State.IN_FLIGHT, Why.NONE)
                            .from(
                                    entry.tells()
                                            ? statesOf(entry, before.getOrDefault(id, Map.of()))
                                            : Map.of())
                            .begun(begins(entry, now)));
        }
        replaceEach(begun, false);
    }

    /**
     * When the write of a command about to be sent began: now, but for one a part of which may
     * stand from a write that ended in no try, as one the tracker's limit cut off: that write's
     * begin is kept, so what it made is still known by its making. A create keeps it unknown where
     * nobody kept it.
     */
    private Instant begins(final Entry entry, final Instant now) {
        if (!entry.resumed()) {
            return now;
        }
        if (!entry.begun().equals(NOW)) {
            return entry.begun();
        }
        return HeldSaveLines.makes(entry.kind()) && NOW.equals(since(entry.id())) ? NOW : now;
    }

    /**
     * When the earliest earlier write of a command that may have made something began, by the
     * planner's clock.
     *
     * @param id the command's id
     * @return the time; {@link #NOW} when it is not known, null when no such write was sent
     */
    synchronized @Nullable Instant since(final String id) {
        final Entry entry = entries.get(at(id));
        final List<Instant> begun = new ArrayList<>();
        for (final Entry each : group(entry.group())) {
            for (final Try tried : each.tries()) {
                // A try of several commands is kept on the first of them, with each one's outcome.
                if (tried.outcomes().isEmpty()
                        ? each == entry && tried.result() == State.HELD
                        : tried.outcomes().get(id) == State.HELD) {
                    begun.add(tried.begun());
                }
            }
        }
        if (entry.resumed() && (begun.isEmpty() || !entry.begun().equals(NOW))) {
            begun.add(entry.begun());
        }
        return begun.stream().min(Instant::compareTo).orElse(null);
    }

    /**
     * The states a command's items stood in before it: as read now, but for a command that may
     * stand from an earlier try as read before that one, since the board shows its own move then.
     */
    private static Map<String, String> statesOf(final Entry entry, final Map<String, String> read) {
        final Map<String, String> states = new HashMap<>();
        final Map<String, String> gives = entry.gives();
        read.forEach(
                (item, state) -> {
                    // A state the file could not be read with again is left out of it.
                    if (gives.containsKey(item)
                            && OutboxFile.item(item)
                            && OutboxFile.state(state)) {
                        states.put(item, state);
                    }
                });
        if (entry.resumed()) {
            entry.before()
                    .forEach(
                            (item, state) -> {
                                final @Nullable String now = states.get(item);
                                if (now == null || now.equals(gives.get(item))) {
                                    states.put(item, state);
                                }
                            });
        }
        return states;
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
     * its record due, kept with what a create of them made, until {@link #recorded} is told. A
     * group whose new idea ends it is kept written in the same write, with the story made first: a
     * stop before {@link #keep} then still tells that it stands, and as what.
     *
     * @param ids the commands' ids
     * @param created what each create of them made, by the command's id
     * @throws IllegalStateException for a command not begun; then none is marked
     */
    synchronized void done(
            final List<String> ids, final Map<String, CommandOutcome.Created> created) {
        done(ids, created, null);
    }

    /**
     * Marks commands written as {@link #done(List, Map)} does; a group they end whole is kept as
     * ended in the same write, with what it left.
     *
     * @param ids the commands' ids
     * @param created what each create of the group made, by the command's id
     * @param left what the group left when these end it, or null when it is not known yet
     * @throws IllegalStateException for a command not begun; then none is marked
     */
    synchronized void done(
            final List<String> ids,
            final Map<String, CommandOutcome.Created> created,
            final @Nullable Left left) {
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
        replaceEach(written, true, due, created, left);
    }

    /**
     * Removes the marks of commands whose record was written, in one write of the file; a group
     * written whole then leaves it. A command with no mark is passed over.
     *
     * @param ids the commands' ids
     */
    synchronized void recorded(final List<String> ids) {
        recorded(ids, null);
    }

    /**
     * Queues the comments that name a task on what commands of it changed, and removes the marks of
     * those commands in the same write of the file: a stop before it leaves the marks for the next
     * start, one after it the comments waiting, so each is written and none twice. Commands with no
     * mark left queue nothing.
     *
     * @param ids the commands' ids
     * @param comments the comments, a group of its own, or null when there is none to write
     * @return whether a mark was removed and the group queued
     * @throws WorkRefusal when the file has no room for it or cannot be written: the marks stay
     */
    synchronized boolean recorded(final List<String> ids, final @Nullable CommandGroup comments) {
        running();
        final Set<String> of = new HashSet<>(ids);
        final List<RecordDue> due =
                recordsDue.stream().filter(mark -> !of.contains(mark.id())).toList();
        if (due.size() == recordsDue.size()) {
            return false;
        }
        final Map<Integer, Entry> added = new LinkedHashMap<>();
        if (comments != null) {
            entries(comments, ids())
                    .forEach(entry -> added.put(entries.size() + added.size(), entry));
        }
        replaceEach(added, true, due);
        if (comments != null) {
            comments.commands().forEach(command -> live.put(command.id(), command));
        }
        return true;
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
            return State.DONE;
        }
        return ended(at, may ? State.HELD : State.REFUSED, why, Answer.of(cause), may && untold);
    }

    /**
     * A command that does not stand, as the store's call left it.
     *
     * @param id the command's id
     * @param cause what refused it or kept its outcome unknown
     * @param may whether it may stand in part or whole
     * @param untold whether the tracker did not tell whether it stands
     * @param places the places of a conflict, empty for any other
     * @param moved the item that moved, for a conflict; empty for any other
     * @param looked how the tracker's side and the store looked for it
     */
    record Failed(
            String id,
            Throwable cause,
            boolean may,
            boolean untold,
            List<String> places,
            String moved,
            Looked looked) {

        /** A command its call failed for. */
        Failed(final String id, final Throwable cause, final boolean may, final boolean untold) {
            this(id, cause, may, untold, List.of(), "", Looked.NOT);
        }

        /** The same failure, with what a look of the store showed. */
        Failed shown(final boolean stands) {
            return new Failed(
                    id,
                    cause,
                    may,
                    untold,
                    places,
                    moved,
                    new Looked(looked.up(), looked.matches(), stands));
        }
    }

    /**
     * How a command that may stand was looked for.
     *
     * @param up whether the tracker's side looked it up to the end
     * @param matches what it found that may be the command's write
     * @param stands whether the store's own look shows it standing, or null when the board tells
     */
    record Looked(boolean up, List<String> matches, @Nullable Boolean stands) {

        /** Not looked for. */
        static final Looked NOT = new Looked(false, List.of(), null);

        /** Keeps the matches the file takes. */
        Looked {
            matches = matches.stream().filter(OutboxFile::item).limit(MOST_MATCHES).toList();
        }
    }

    /**
     * Ends the commands of one call that do not stand, each by its own outcome, in one write of the
     * file: done when the board shows every part of one that may stand, held when it may stand and
     * the board does not show it, refused otherwise. A command that was not sent and cannot stand
     * without one that ended so is held with it; any other is left to be sent. Commands that failed
     * for one and the same failure are one try with each one's outcome, kept on the first of them.
     *
     * @param failed the commands that do not stand, in their group's order
     * @param unsent the commands of the same call that were not sent
     * @param board the board read after the call, or null when none was read
     * @return the state each command ended in, by its id; one left to be sent is not named
     */
    synchronized Map<String, State> end(
            final List<Failed> failed, final List<String> unsent, final @Nullable Board board) {
        running();
        if (failed.isEmpty()) {
            return Map.of();
        }
        final Map<String, State> states = new LinkedHashMap<>();
        for (final Failed each : failed) {
            final Entry entry = entries.get(inFlight(each.id()));
            // One begun before may stand whatever refuses it now, its own write being the change.
            final boolean may = each.may() || entry.resumed();
            states.put(
                    each.id(),
                    may && stands(each, entry, board)
                            ? State.DONE
                            : may ? State.HELD : State.REFUSED);
        }
        final Map<Integer, Entry> with = new LinkedHashMap<>();
        final List<RecordDue> due = new ArrayList<>(recordsDue);
        final Instant now = clock.instant();
        final Map<String, Why> stops = new HashMap<>();
        final Map<Throwable, Map<String, State>> calls = new java.util.IdentityHashMap<>();
        failed.forEach(
                each ->
                        calls.computeIfAbsent(root(each.cause()), why -> new LinkedHashMap<>())
                                .put(
                                        each.id(),
                                        java.util.Objects.requireNonNull(states.get(each.id()))));
        final Set<Throwable> tried =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (final Failed each : failed) {
            final int at = inFlight(each.id());
            final Entry entry = entries.get(at);
            final State state = java.util.Objects.requireNonNull(states.get(each.id()));
            if (state == State.DONE) {
                final @Nullable RecordDue mark = RecordDue.of(entry, null);
                if (mark != null) {
                    due.add(mark);
                }
                with.put(at, entry.to(State.DONE, Why.NONE));
                continue;
            }
            final Why why =
                    each.moved().isEmpty()
                            ? Why.of(each.cause())
                            : Why.kept("Changed", each.moved(), "", each.places(), "");
            stops.put(each.id(), why);
            final Throwable call = root(each.cause());
            if (!tried.add(call)) {
                with.put(at, entry.to(state, why));
                continue;
            }
            final Map<String, State> outcomes = java.util.Objects.requireNonNull(calls.get(call));
            with.put(
                    at,
                    entry.ended(
                            new Try(
                                    now,
                                    state,
                                    why,
                                    each.moved().isEmpty() ? Answer.of(each.cause()) : Answer.NONE,
                                    entry.begun().isAfter(now) ? NOW : entry.begun(),
                                    state == State.HELD && each.untold(),
                                    state == State.HELD && each.untold() && each.looked().up(),
                                    state == State.HELD && each.untold()
                                            ? each.looked().matches()
                                            : List.of(),
                                    outcomes.size() > 1 ? outcomes : Map.of())));
        }
        final Map<String, State> fallen = new LinkedHashMap<>();
        if (!stops.isEmpty()) {
            final String group = entries.get(at(failed.getFirst().id())).group();
            for (int at = 0; at < entries.size(); at++) {
                final Entry entry = entries.get(at);
                if (!entry.group().equals(group)
                        || entry.state() != State.QUEUED && !unsent.contains(entry.id())) {
                    continue;
                }
                final @Nullable Why why =
                        entry.needs().stream()
                                .map(stops::get)
                                .filter(java.util.Objects::nonNull)
                                .findFirst()
                                .orElse(null);
                if (why != null) {
                    with.put(at, entry.to(State.HELD, why));
                    stops.put(entry.id(), why);
                    fallen.put(entry.id(), State.HELD);
                }
            }
        }
        replaceEach(with, true, due);
        states.putAll(fallen);
        return states;
    }

    /** Whether a command that may stand does: as the store's look told, else as the board shows. */
    private static boolean stands(
            final Failed failed, final Entry entry, final @Nullable Board board) {
        final @Nullable Boolean stands = failed.looked().stands();
        return stands != null
                ? stands
                : board != null && OutboxRecovery.shows(command(entry), board);
    }

    /**
     * When a command's write began.
     *
     * @param id the command's id
     * @return the time, or {@link #NOW} when it is not known
     */
    synchronized Instant begun(final String id) {
        return entries.get(at(id)).begun();
    }

    /** What a failure goes back to: one call's failure told for each of its commands is one. */
    private static Throwable root(final Throwable cause) {
        Throwable at = cause;
        for (int depth = 0; at.getCause() != null && depth < 16; depth++) {
            at = at.getCause();
        }
        return at;
    }

    /**
     * Ends a group refused whole before any of it was begun, in one write of the file: it leaves
     * the commands, and its reason and what it would have written can be read as long as it is
     * kept.
     *
     * @param group the group's id
     * @param cause what refused it
     * @throws IllegalStateException when a command of it was begun
     */
    synchronized void refuse(final String group, final Throwable cause) {
        running();
        if (!fresh(group)) {
            throw new IllegalStateException("The group " + group + " was begun.");
        }
        final List<Entry> of = group(group);
        final Why why = Why.of(cause);
        final Map<String, State> outcomes = new LinkedHashMap<>();
        of.forEach(entry -> outcomes.put(entry.id(), State.REFUSED));
        final List<Entry> refused = new ArrayList<>();
        for (final Entry entry : of) {
            refused.add(
                    refused.isEmpty()
                            ? entry.ended(
                                    new Try(
                                            clock.instant(),
                                            State.REFUSED,
                                            why,
                                            Answer.of(cause),
                                            NOW,
                                            false,
                                            false,
                                            List.of(),
                                            of.size() > 1 ? outcomes : Map.of()))
                            : entry.to(State.REFUSED, why));
        }
        ended(
                refusal(refused, "", Map.of(), Map.of(), ended + 1),
                entries.stream().filter(e -> !e.group().equals(group)).toList(),
                recordsDue);
    }

    /** A refused group as it is kept once its caller was told, with what its written part left. */
    private Saved refusal(
            final List<Entry> of,
            final String revision,
            final Map<String, Made> made,
            final Map<String, String> left,
            final long number) {
        final Entry first =
                of.stream()
                        .filter(e -> e.state() == State.REFUSED)
                        .findFirst()
                        .or(() -> of.stream().filter(Entry::stopped).findFirst())
                        .orElseThrow();
        final List<Entry> stand = of.stream().filter(e -> e.state() == State.DONE).toList();
        final Map<String, String> versions = new HashMap<>(left);
        versions.keySet().retainAll(items(stand, made));
        final Moved moved = Moved.by(stand);
        return new Saved(
                first.group(),
                first.window(),
                clock.instant(),
                revision,
                List.copyOf(items(stand.isEmpty() ? of : stand, made)),
                first.window().isEmpty() ? Map.of() : versions,
                Note.NONE,
                number,
                first.caller(),
                first.why(),
                moved.before(),
                moved.after(),
                madeInStories(stand, made),
                of.stream().filter(Entry::stopped).toList(),
                numbers(stand, made),
                moved.rules());
    }

    /**
     * Tells whether a command of a group kept was refused or is held.
     *
     * @param group the group's id
     * @return whether one is
     */
    synchronized boolean stopped(final String group) {
        return entries.stream().anyMatch(e -> e.group().equals(group) && e.stopped());
    }

    /**
     * Puts commands waiting or begun on the versions earlier writes of their own group left, in one
     * write of the file, so the group's own write is no change to refuse the rest for.
     *
     * @param ids the commands' ids
     * @param left the versions left, by item id
     */
    synchronized void rejudge(
            final List<String> ids, final Map<String, org.fuin.porelo.planner.store.Version> left) {
        running();
        final Map<Integer, Entry> moved = new LinkedHashMap<>();
        for (final String id : ids) {
            final int at = at(id);
            final Entry entry = entries.get(at);
            final Map<String, String> judged = new LinkedHashMap<>(entry.judged());
            judged.replaceAll(
                    (item, version) -> {
                        final org.fuin.porelo.planner.store.@Nullable Version now = left.get(item);
                        return now == null ? version : now.value();
                    });
            if (!judged.equals(entry.judged())) {
                moved.put(at, entry.judged(judged));
            }
        }
        if (moved.isEmpty()) {
            return;
        }
        replaceEach(moved, false);
        for (final Entry entry : moved.values()) {
            live.computeIfPresent(
                    entry.id(),
                    (id, command) -> org.fuin.porelo.planner.store.Rebasing.of(command, left));
        }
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
                Why.kept("Changed", moved, "", places, ""),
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
    }

    /**
     * Whether whoever made a group of this source settles it in a record of its own.
     *
     * @param group the group's id
     * @return false for a window's save
     */
    synchronized boolean settles(final String group) {
        return group(group).getFirst().settles();
    }

    /**
     * Whether a plan is told where the items of a group of this source came from, for one of its
     * commands at least.
     *
     * @param group the group's id
     * @return false for a run's save that names no work rule
     */
    synchronized boolean tells(final String group) {
        return group(group).stream().anyMatch(Entry::tells);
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
     * wait given has passed, {@link #MOST_WAIT} at the longest, and is then sent again by the
     * planner itself.
     *
     * @param ids the commands' ids, in their group's order
     * @param wait how long the tracker asked not to be asked again
     * @return when they may be sent again, in UTC
     * @throws IllegalStateException for a command not begun; then none is put back
     */
    synchronized Instant waitFor(final List<String> ids, final java.time.Duration wait) {
        return waitFor(ids, wait, Set.of());
    }

    /**
     * Puts begun commands back to wait as {@link #waitFor(List, java.time.Duration)} does, those of
     * which a part stands marked so: sent again, only their missing part is written.
     *
     * @param ids the commands' ids, in their group's order
     * @param wait how long the tracker asked not to be asked again
     * @param partly the ids of those of which a part stands
     * @return when they may be sent again, in UTC
     * @throws IllegalStateException for a command not begun; then none is put back
     */
    synchronized Instant waitFor(
            final List<String> ids, final java.time.Duration wait, final Set<String> partly) {
        running();
        final Instant until =
                clock.instant().plus(wait.compareTo(MOST_WAIT) > 0 ? MOST_WAIT : wait);
        final Map<Integer, Entry> waiting = new LinkedHashMap<>();
        for (final String id : ids) {
            final int at = inFlight(id);
            final Entry entry = entries.get(at);
            final boolean again = entry.resumed() || partly.contains(id);
            waiting.put(
                    at,
                    entry.to(State.QUEUED, Why.NONE)
                            .until(until)
                            .begun(again ? entry.begun() : NOW)
                            .resumed(again));
        }
        replaceEach(waiting, false);
        // Judged already, and a part of it stands: its rule would refuse what it did itself.
        partly.forEach(live::remove);
        return until;
    }

    /** How long after a try whose end was not told a read is trusted to show what it wrote. */
    private volatile java.time.Duration untoldWait = UnknownOutcomes.WAIT;

    /** Sets how long after a try whose end was not told a read is trusted to show its write. */
    void untoldWaits(final java.time.Duration wait) {
        untoldWait = wait;
    }

    /**
     * How long after a try whose end was not told a read is trusted to show what it wrote.
     *
     * @return the wait
     */
    java.time.Duration untoldWait() {
        return untoldWait;
    }

    /**
     * Whether a group is a stage's result a stop cut off as it was sent, which waits until the
     * tracker must show what it wrote and is then sent by the planner itself. One the tracker's
     * limit put back keeps when its write began, and is none: it keeps its place and what it was
     * judged on.
     *
     * @param group the group's id
     * @return true for such a group of this source, its wait passed or not
     */
    synchronized boolean resultCutOff(final String group) {
        return entries.stream()
                .anyMatch(
                        e ->
                                e.group().equals(group)
                                        && e.kind().equals(RESULT_KIND)
                                        && e.state() == State.QUEUED
                                        && e.resumed()
                                        && e.waits()
                                        && e.begun().equals(NOW));
    }

    /**
     * Whether a held stage's result of one of the issues has a try whose end was not told and that
     * the tracker may still not show.
     *
     * @param issues the issues' ids
     * @return true until the wait after the newest such try has passed
     */
    synchronized boolean settling(final Set<String> issues) {
        return entries.stream()
                .filter(e -> e.kind().equals(RESULT_KIND) && e.state() == State.HELD)
                .filter(e -> issues.contains(e.target()))
                .map(Entry::group)
                .distinct()
                .anyMatch(this::settling);
    }

    /**
     * Whether a group is a stage's result with a try whose end was not told and that the tracker
     * may still not show.
     *
     * @param group the group's id
     * @return true until the wait after the newest such try has passed
     */
    synchronized boolean settling(final String group) {
        final List<Try> untold =
                entries.stream()
                        .filter(e -> e.group().equals(group) && e.kind().equals(RESULT_KIND))
                        .flatMap(e -> e.tries().stream())
                        .filter(UnknownOutcomes::untold)
                        .toList();
        if (untold.isEmpty()) {
            return false;
        }
        final Instant now = clock.instant();
        return untold.stream().anyMatch(each -> now.isBefore(each.at().plus(untoldWait)));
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
     * @param counts says by a group's id whether it is asked for
     * @return the time, or empty when no such group waits for the tracker
     */
    synchronized java.util.Optional<Instant> nextWait(
            final java.util.function.Predicate<String> counts) {
        return next().stream()
                .filter(e -> e.waits() && counts.test(e.group()))
                .map(Entry::notBefore)
                .min(Instant::compareTo);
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

    /**
     * Whether a command of a group is begun and its end is not known.
     *
     * @param group the group's id
     * @return true while one of it stands begun in the file
     */
    synchronized boolean cutInWrite(final String group) {
        return entries.stream()
                .anyMatch(e -> e.group().equals(group) && e.state() == State.IN_FLIGHT);
    }

    /**
     * The groups of {@link #waiting} of which nothing was begun before, so none may stand already.
     *
     * @return their ids, in order
     */
    synchronized List<String> untried() {
        final Set<String> begun = new HashSet<>();
        entries.stream().filter(Entry::resumed).forEach(e -> begun.add(e.group()));
        return waiting().stream().filter(group -> !begun.contains(group)).toList();
    }

    /** Each group's next command that waits, unless one of it is under way, in the file's order. */
    private List<Entry> next() {
        final Set<String> begun = new HashSet<>();
        entries.stream()
                .filter(e -> e.state() == State.IN_FLIGHT)
                .forEach(e -> begun.add(e.group()));
        final Map<String, Entry> next = new LinkedHashMap<>();
        entries.stream()
                .filter(e -> e.state() == State.QUEUED && !begun.contains(e.group()))
                .forEach(e -> next.putIfAbsent(e.group(), e));
        return List.copyOf(next.values());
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
     * @return true for such a group
     */
    synchronized boolean refusedUnwritten(final String group) {
        final List<Entry> of = entries.stream().filter(e -> e.group().equals(group)).toList();
        if (of.isEmpty() || !of.getFirst().settles()) {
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
        final List<Entry> own = entries.stream().filter(e -> e.group().equals(group)).toList();
        final List<Entry> stand = own.stream().filter(e -> e.state() == State.DONE).toList();
        if (stand.stream().anyMatch(e -> !e.settles())) {
            // It ends as refused part way, so what of it stands is still told, its moves and the
            // items it made, and is not written a second time.
            final Set<String> ids = new HashSet<>();
            own.forEach(e -> ids.add(e.id()));
            final Part known = part(parts, group);
            ended(
                    refusal(own, "", known.made(), known.left(), ended + 1),
                    entries.stream().filter(e -> !e.group().equals(group)).toList(),
                    recordsDue.stream().filter(mark -> !ids.contains(mark.id())).toList());
            LOG.info(
                    "Dropped the rest of the held group {} of project {}",
                    LogText.of(group),
                    LogText.of(project));
            return;
        }
        final @Nullable Saved part = standingPart(own, ended + 1);
        if (part != null) {
            ended(
                    part,
                    entries.stream()
                            .map(e -> e.group().equals(group) ? e.from(Map.of()) : e)
                            .toList(),
                    recordsDue);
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
     * Lets go of a group of this source refused with surely nothing of it written, kept for the
     * person or as ended, as one that never came: its caller makes the same save anew.
     *
     * @param group the group's id
     * @return whether it was let go; false when any of it stands or may stand, waits or is begun
     */
    synchronized boolean letGo(final String group) {
        running();
        final List<Entry> of = entries.stream().filter(e -> e.group().equals(group)).toList();
        if (!of.isEmpty()) {
            // One that may have written is held, never refused, also when a later try was refused.
            if (!of.stream().allMatch(e -> e.state() == State.REFUSED)) {
                return false;
            }
            removed(group, earlier);
            return true;
        }
        final Saved ended = saved(group).orElse(null);
        if (ended == null || !unwritten(ended)) {
            return false;
        }
        final List<Saved> others =
                written.stream().filter(saved -> !saved.group().equals(group)).toList();
        disk.write(
                new Document(
                        FORMAT,
                        project,
                        source,
                        entries,
                        earlier,
                        recordsDue,
                        others,
                        this.ended,
                        parts),
                MOST,
                () -> written = others);
        return true;
    }

    /**
     * Tells whether each command of a group stands or is surely unwritten, and gives up what the
     * outbox keeps of those unwritten, so nobody sends them once the caller took back the others.
     *
     * @param group the group's id
     * @return whether the group ended; false while any of it waits, is begun or may stand unseen,
     *     and for one kept from another source
     */
    synchronized boolean ends(final String group) {
        running();
        if (earlier.stream()
                .flatMap(each -> each.entries().stream())
                .anyMatch(e -> e.group().equals(group))) {
            return false;
        }
        final List<Entry> of = entries.stream().filter(e -> e.group().equals(group)).toList();
        if (!of.stream().allMatch(e -> e.state() == State.DONE || surelyUnwritten(e))) {
            return false;
        }
        if (of.stream().anyMatch(Entry::stopped)) {
            drop(group);
        }
        return true;
    }

    /**
     * Whether a group kept as refused had no command written: it then names what it would have
     * written, and none of its commands stands behind one that is not kept refused beside it, as
     * two commands of one item always do.
     */
    private static boolean unwritten(final Saved ended) {
        final Set<String> refused = new HashSet<>();
        final Set<String> targets = new java.util.LinkedHashSet<>();
        for (final Entry entry : ended.refused()) {
            refused.add(entry.id());
            targets.add(entry.target());
        }
        return ended.stopped()
                && !refused.isEmpty()
                && ended.items().equals(List.copyOf(targets))
                && ended.refused().stream().allMatch(entry -> refused.containsAll(entry.needs()));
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
        landed(group, revision, items, Note.FOUND);
    }

    /**
     * Takes a held group out of the file and keeps it as {@link #landed(String, String, List)}
     * does, with how the planner ended it: found written, or needless.
     *
     * @param group the group's id
     * @param revision the revision of the board it was judged by, empty for none
     * @param items the items it wrote, made or would have written
     * @param note how the planner ended it
     * @throws IllegalStateException for a group not held
     */
    synchronized void landed(
            final String group, final String revision, final List<String> items, final Note note) {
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
        final boolean shown =
                revision.length() <= 200 && revision.chars().allMatch(c -> c >= '!' && c <= '~');
        final Moved moved =
                Moved.by(
                        note == Note.FOUND
                                ? of
                                : of.stream().filter(e -> e.state() == State.DONE).toList());
        final Map<String, Made> made = madeAsFound(of, items, note);
        // What an answered create of the group made was judged by no board, as it stands: it is
        // named with what was.
        final Set<String> wrote = new java.util.LinkedHashSet<>();
        final Map<String, Made> answered = part(parts, group).made();
        for (final Entry entry : of) {
            final @Nullable Made one = answered.get(entry.id());
            if (one != null) {
                wrote.add(one.item());
                wrote.addAll(one.issues());
            }
        }
        wrote.addAll(items);
        ended(
                new Saved(
                        group,
                        of.getFirst().window(),
                        clock.instant(),
                        shown ? revision : "",
                        List.copyOf(wrote),
                        Map.of(),
                        note,
                        ended + 1,
                        of.getFirst().caller(),
                        Why.NONE,
                        moved.before(),
                        moved.after(),
                        madeInStories(of, made),
                        List.of(),
                        numbers(of, made),
                        moved.rules()),
                left,
                due);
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
     * @param found the ids of its commands found standing, which are marked written and not sent
     * @param versions the versions the group's own write left of the items the rest is judged on
     * @throws IllegalStateException for a group not held, or one kept from another source
     */
    synchronized void resendUntold(
            final String group,
            final List<String> found,
            final Map<String, org.fuin.porelo.planner.store.Version> versions) {
        running();
        final Map<Integer, Entry> standing = new LinkedHashMap<>();
        final List<RecordDue> due = new ArrayList<>(recordsDue);
        final List<String> rest = new ArrayList<>();
        for (final Entry entry : group(group)) {
            if (entry.state() == State.DONE) {
                continue;
            }
            if (!found.contains(entry.id())) {
                rest.add(entry.id());
                continue;
            }
            standing.put(at(entry.id()), entry.to(State.DONE, Why.NONE));
            final @Nullable RecordDue mark = RecordDue.of(entry, null);
            if (mark != null) {
                due.add(mark);
            }
        }
        if (!standing.isEmpty()) {
            replaceEach(standing, true, due);
        }
        rejudge(rest, versions);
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
        if (of.getFirst().settles()) {
            throw new IllegalStateException(
                    "The group "
                            + group
                            + " is settled by the run that made it, which repairs it after its"
                            + " halt.");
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
        final Document document = fitted(next, recordsDue, written, ended);
        if (worst(document) > MOST - RESERVE) {
            throw disk.unavailable("The outbox has no room for this save.");
        }
        final List<Saved> kept = document.written();
        disk.writeCall(
                document,
                MOST,
                () -> {
                    entries = List.copyOf(next);
                    went(written, kept);
                    written = List.copyOf(kept);
                    parts = document.parts();
                });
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
        final List<Part> stand = standing(parts, left);
        disk.writeCall(
                new Document(FORMAT, project, source, left, kept, due, written, ended, stand),
                MOST,
                () -> {
                    parts = stand;
                    gone.forEach(e -> live.remove(e.id()));
                    entries = left;
                    earlier = kept;
                    recordsDue = due;
                });
    }

    /**
     * Ends the command at the index in the state given, and holds the commands of its group that
     * wait and cannot stand without it. One begun with it keeps its own state: the runner ends each
     * command of a write by its own outcome, and the next open settles one left begun.
     */
    private State ended(
            final int at,
            final State state,
            final Why why,
            final Answer answer,
            final boolean untold) {
        final Entry entry = entries.get(at);
        final Map<Integer, Entry> with = new LinkedHashMap<>();
        final Instant now = clock.instant();
        with.put(
                at,
                entry.ended(
                        new Try(
                                now,
                                state,
                                why,
                                answer,
                                entry.begun().isAfter(now) ? NOW : entry.begun(),
                                untold)));
        final Set<String> stopped = new HashSet<>(Set.of(entry.id()));
        for (int after = at + 1;
                after < entries.size() && entries.get(after).group().equals(entry.group());
                after++) {
            final Entry later = entries.get(after);
            if (later.state() == State.QUEUED
                    && later.needs().stream().anyMatch(stopped::contains)) {
                with.put(after, later.to(State.HELD, why));
                stopped.add(later.id());
            }
        }
        replaceEach(with, false);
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
     * The commands of a group as {@link #left} tells them, without those refused or held, which the
     * planner does not send by itself.
     *
     * @param group the group's id
     * @param queuedHere whether those queued in this run are asked for, or those read back
     * @return the commands in order
     */
    synchronized List<Command> leftToSend(final String group, final boolean queuedHere) {
        return group(group).stream()
                .filter(entry -> entry.state() == State.QUEUED || entry.state() == State.IN_FLIGHT)
                .filter(entry -> live.containsKey(entry.id()) == queuedHere)
                .map(entry -> command(entry.id()))
                .toList();
    }

    /**
     * Until when a group waits for the tracker, whatever became of its other commands.
     *
     * @param group the group's id
     * @return the time, or empty when nothing of it waits so or the outbox holds it no more
     */
    synchronized java.util.Optional<Instant> waitsUntil(final String group) {
        return next().stream()
                .filter(entry -> entry.group().equals(group) && entry.waits())
                .map(Entry::notBefore)
                .findFirst();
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

    /**
     * Replaces the entries at the indexes given, in one write of the file; those at the indexes
     * after the last are added.
     */
    private void replaceEach(final Map<Integer, Entry> with, final boolean prune) {
        replaceEach(with, prune, recordsDue);
    }

    /** Replaces the entries at the indexes given and the records due, in one write of the file. */
    private void replaceEach(
            final Map<Integer, Entry> with, final boolean prune, final List<RecordDue> due) {
        replaceEach(with, prune, due, Map.of(), null);
    }

    /**
     * As {@link #replaceEach(Map, boolean, List)}; a group every command of which stands then is
     * kept as ended in the same write.
     */
    private void replaceEach(
            final Map<Integer, Entry> with,
            final boolean prune,
            final List<RecordDue> due,
            final Map<String, CommandOutcome.Created> created,
            final @Nullable Left left) {
        final List<Entry> next = new ArrayList<>(entries);
        with.forEach(
                (at, entry) -> {
                    if (entry.state() == State.HELD
                            && (at >= entries.size() || entries.get(at).state() != State.HELD)) {
                        logHeld(entry);
                    }
                });
        with.forEach(
                (at, entry) -> {
                    if (at == next.size()) {
                        next.add(entry);
                    } else {
                        next.set(at, entry);
                    }
                });
        final boolean grows = next.size() > entries.size();
        final List<RecordDue> marks = List.copyOf(due);
        final Ending ending =
                prune ? leaving(next, marks, written, ended, parts, created, left) : stopping(next);
        final List<Entry> kept =
                prune
                        ? OutboxRecovery.pruned(ending.without(next), due)
                        : List.copyOf(ending.without(next));
        final List<Part> stand = standing(known(next, created, left), kept);
        final Document document =
                ending.ended() == ended && !grows
                        ? new Document(
                                FORMAT, project, source, kept, earlier, marks, written, ended,
                                stand)
                        : fitted(kept, marks, ending.written(), ending.ended(), stand);
        if (grows && worst(document) > MOST - RESERVE) {
            throw disk.unavailable("The outbox has no room for this save.", false);
        }
        disk.write(
                document,
                MOST,
                () -> {
                    final Set<String> stay = new HashSet<>();
                    kept.forEach(entry -> stay.add(entry.id()));
                    entries.stream()
                            .filter(entry -> !stay.contains(entry.id()))
                            .forEach(entry -> live.remove(entry.id()));
                    entries = kept;
                    recordsDue = marks;
                    ended = document.ended();
                    went(ending.written(), document.written());
                    written = document.written();
                    parts = stand;
                });
    }

    /** What is known of the groups in part, with what a write made and left. */
    private List<Part> known(
            final List<Entry> next,
            final Map<String, CommandOutcome.Created> created,
            final @Nullable Left left) {
        List<Part> known = parts;
        for (final Entry entry : next) {
            final CommandOutcome.@Nullable Created one = created.get(entry.id());
            if (one != null) {
                final Part part = part(known, entry.group());
                final Map<String, Made> made = new LinkedHashMap<>(part.made());
                made.put(entry.id(), new Made(one.item(), one.issues()));
                known = with(known, new Part(part.group(), part.told(), made, part.left()));
            }
        }
        if (left != null && !left.left().isEmpty()) {
            final Part part = part(known, left.group());
            final Map<String, String> versions = new LinkedHashMap<>(part.left());
            versions.putAll(left.left());
            known = with(known, new Part(part.group(), part.told(), part.made(), versions));
        }
        return known;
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
