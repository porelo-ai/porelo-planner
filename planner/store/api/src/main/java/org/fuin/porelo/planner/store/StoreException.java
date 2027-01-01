package org.fuin.porelo.planner.store;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Why the store could not answer; each kind is its own subclass, so the window can say what to do.
 */
public abstract sealed class StoreException extends RuntimeException
        permits StoreException.NoSuchStory,
                StoreException.NoSuchIssue,
                StoreException.WorkflowMissing,
                StoreException.CredentialRefused,
                StoreException.NoForgeAccess,
                StoreException.VaultLocked,
                StoreException.Unreachable,
                StoreException.Unreadable,
                StoreException.ItemsDirectoryRefused,
                StoreException.StaleRevision,
                StoreException.Changed,
                StoreException.BasisIncomplete,
                StoreException.NotSavable,
                StoreException.InStory,
                StoreException.Busy,
                StoreException.Loading,
                StoreException.PartlySaved,
                StoreException.LabelsNotKept,
                StoreException.Fault {

    private static final long serialVersionUID = 1L;

    private final String subject;

    /** The forge's own answer, once a store gave it. */
    private transient volatile @Nullable ForgeAnswer answer;

    private StoreException(final String subject, final String message) {
        super(message);
        this.subject = subject;
    }

    /**
     * Keeps the forge's own answer that this refusal stands for; a store gives it once, where it
     * turns the forge's refusal into this one.
     *
     * @param given the answer, its words already cleaned
     * @return this refusal
     * @throws IllegalStateException when it holds an answer already
     */
    public final StoreException answered(final ForgeAnswer given) {
        if (answer != null) {
            throw new IllegalStateException("The refusal holds the forge's answer already.");
        }
        answer = given;
        return this;
    }

    /**
     * Answers the forge's own answer that this refusal stands for.
     *
     * @return the answer, or empty when the refusal is the store's own or the forge gave none
     */
    public final java.util.Optional<ForgeAnswer> answer() {
        return java.util.Optional.ofNullable(answer);
    }

    /**
     * The kinds a store gives before it writes anything of the write refused: a write refused with
     * one of them wrote nothing, every other failure may have written part of it. A store answers
     * Busy only while it waits for the project's lock or a read, or when the board moved under
     * every attempt and none of them was kept, so a busy store wrote nothing either; it answers
     * RateLimited only for a write the tracker turned away before writing any of it.
     */
    public static final java.util.Set<String> BEFORE_WRITING =
            java.util.Set.of(
                    "Changed",
                    "BasisIncomplete",
                    "StaleRevision",
                    "NotSavable",
                    "NoForgeAccess",
                    "VaultLocked",
                    "Busy",
                    "Fault",
                    "RateLimited");

    /**
     * Tells whether a write's failure is a refusal given before anything was written.
     *
     * @param cause what the write threw
     * @return true only for a refusal of a kind in {@link #BEFORE_WRITING}, a text refused for what
     *     it holds and a write the store does not offer
     */
    public static boolean refusedBeforeWriting(final Throwable cause) {
        // A store that offers no such write says so before it calls anything.
        return cause instanceof UnsupportedOperationException none
                        && PlanningStore.NOT_OFFERED.equals(none.getMessage())
                // A text is refused for what it holds, before any call.
                || cause instanceof TextEdit.Refused
                || cause instanceof StoreException refusal
                        && BEFORE_WRITING.contains(refusal.getClass().getSimpleName());
    }

    /**
     * Answers what the refusal is about.
     *
     * @return the story's or the issue's id, or the repository's name
     */
    public String subject() {
        return subject;
    }

    /** The board has no story of that id. */
    public static final class NoSuchStory extends StoreException {
        private static final long serialVersionUID = 1L;

        /**
         * Names the story.
         *
         * @param id the id asked for
         */
        public NoSuchStory(final String id) {
            super(Ids.story(id), "No story " + id);
        }
    }

    /** The board has no issue of that id. */
    public static final class NoSuchIssue extends StoreException {
        private static final long serialVersionUID = 1L;

        /**
         * Names the issue.
         *
         * @param id the id asked for
         */
        public NoSuchIssue(final String id) {
            super(Ids.issue(id), "No issue " + id);
        }
    }

    /** The project's repository has no workflow. */
    public static final class WorkflowMissing extends StoreException {
        private static final long serialVersionUID = 1L;

        /**
         * Names the repository.
         *
         * @param repository the name of the project's repository
         */
        public WorkflowMissing(final String repository) {
            super(
                    Ids.name(repository),
                    "Repository " + repository + " has no stories/workflow.yml");
        }
    }

    /** A repository refused the person's Git login, or would have asked for one. */
    public static final class CredentialRefused extends StoreException {
        private static final long serialVersionUID = 1L;

        /**
         * Names the repository, never the credential.
         *
         * @param repository the name of the repository that needs a login
         */
        public CredentialRefused(final String repository) {
            super(
                    Ids.name(repository),
                    "Repository " + repository + " needs a Git login that works without a prompt");
        }
    }

    /**
     * The forge's API cannot be used with the person's access: the vault lends no token for its
     * address, or the forge refuses the token for a right it lacks.
     */
    public static final class NoForgeAccess extends StoreException {
        private static final long serialVersionUID = 1L;

        private static final Pattern RIGHT = Pattern.compile("[A-Za-z][A-Za-z0-9 _-]{0,63}");

        private final @Nullable String right;

        /**
         * Names the forge's address and the right it lacks, never the token; the words are fixed.
         *
         * @param address the forge's origin, {@code https} with a host and nothing else
         * @param right the right the forge names as missing, or null when it names none or no token
         *     is lent
         * @throws IllegalArgumentException if the address is no such origin or the right is not a
         *     plain name
         */
        public NoForgeAccess(final String address, final @Nullable String right) {
            super(
                    origin(address),
                    right == null
                            ? "The person's access to " + address + " is missing or refused"
                            : "The person's access to "
                                    + address
                                    + " lacks the right "
                                    + checked(right));
            this.right = right;
        }

        /**
         * Answers the right the forge names as missing.
         *
         * @return the right, or null
         */
        public @Nullable String right() {
            return right;
        }

        private static String origin(final String address) {
            final URI uri;
            try {
                uri = new URI(address);
            } catch (final URISyntaxException unparsable) {
                // Not kept as the cause: its message repeats the address, which may hold a
                // credential.
                throw new IllegalArgumentException("A forge's address is an https origin");
            }
            TokenSource.checkedOrigin(uri);
            return address;
        }

        private static String checked(final String right) {
            if (!RIGHT.matcher(right).matches()) {
                throw new IllegalArgumentException("A forge's right is a plain name");
            }
            return right;
        }
    }

    /**
     * A repository could not be reached in time. A tracker that limited a write before writing any
     * of it is told as its subclass {@link RateLimited}, so every caller that knows this kind
     * answers it as before.
     */
    public static sealed class Unreachable extends StoreException permits RateLimited {
        private static final long serialVersionUID = 1L;

        /**
         * Names the repository and why, the reason already free of any secret.
         *
         * @param repository the name of the repository
         * @param reason why it could not be reached
         */
        public Unreachable(final String repository, final String reason) {
            this(repository, reason, null);
        }

        /** How long the tracker asked not to be asked again, or null when it named no time. */
        private final java.time.@Nullable Duration retryAfter;

        /**
         * Names the repository and why, and how long the tracker asked not to be asked again.
         *
         * @param repository the name of the repository
         * @param reason why it could not be reached, already free of any secret
         * @param retryAfter how long the tracker asked to wait, or null when it did not limit
         */
        public Unreachable(
                final String repository,
                final String reason,
                final java.time.@Nullable Duration retryAfter) {
            super(
                    Ids.name(repository),
                    "Repository " + repository + " could not be reached: " + reason);
            this.retryAfter = retryAfter;
        }

        /**
         * Answers how long the tracker asked not to be asked again.
         *
         * @return the time, or null when the tracker was not reached for another reason
         */
        public java.time.@Nullable Duration retryAfter() {
            return retryAfter;
        }
    }

    /**
     * The tracker limited its calls and turned a write away before it wrote anything of it, asking
     * not to be asked again for a while; the write may be sent again once that wait has passed.
     */
    public static final class RateLimited extends Unreachable {
        private static final long serialVersionUID = 1L;

        private final java.time.Duration wait;

        /**
         * Names the repository, the tracker's words and its wait.
         *
         * @param repository the name of the repository
         * @param reason the tracker's words, already free of any secret
         * @param retryAfter how long the tracker asked not to be asked again
         */
        public RateLimited(
                final String repository, final String reason, final java.time.Duration retryAfter) {
            super(repository, reason, retryAfter);
            this.wait = retryAfter;
        }

        /**
         * Answers how long the tracker asked not to be asked again.
         *
         * @return the wait the tracker named
         */
        @Override
        public java.time.Duration retryAfter() {
            return wait;
        }
    }

    /** A repository was reached, but what it holds could not be read as a store. */
    public static final class Unreadable extends StoreException {
        private static final long serialVersionUID = 1L;

        /**
         * Names the repository and the fault, the fault already free of any secret.
         *
         * @param repository the name of the repository
         * @param fault what could not be read
         */
        public Unreadable(final String repository, final String fault) {
            super(
                    Ids.name(repository),
                    "Repository " + repository + " could not be read: " + fault);
        }
    }

    /**
     * The directory a local project's stories and issues are kept in cannot be used: it is missing,
     * reached through a link or not the account's alone, or the kept choice of it cannot be read.
     * The planner never falls back to another directory meanwhile.
     */
    public static final class ItemsDirectoryRefused extends StoreException {
        private static final long serialVersionUID = 1L;

        private final @Nullable String directory;

        /**
         * Names the directory and why, the words free of any path.
         *
         * @param directory the directory refused, absolute, or null where none can be named
         * @param reason why, in fixed words
         */
        public ItemsDirectoryRefused(final @Nullable String directory, final String reason) {
            super(directory == null ? "" : directory, reason);
            this.directory = directory;
        }

        /**
         * Answers the directory refused.
         *
         * @return the directory, absolute, or null where none can be named
         */
        public @Nullable String directory() {
            return directory;
        }
    }

    /** A target changed, disappeared or no longer names one item. */
    public static final class Changed extends StoreException {
        private static final long serialVersionUID = 1L;

        private final List<String> ids;

        /** Names every changed target; an empty refusal is invalid. */
        public Changed(final List<String> ids) {
            super(first(ids), "The planning items changed: " + String.join(", ", ids));
            this.ids = List.copyOf(ids);
        }

        /** Answers the changed targets. */
        public List<String> ids() {
            return ids;
        }
    }

    /** The caller supplied no version for one or more targets. */
    public static final class BasisIncomplete extends StoreException {
        private static final long serialVersionUID = 1L;

        private final List<String> missing;

        /** Names every target whose version is missing. */
        public BasisIncomplete(final List<String> missing) {
            super(first(missing), "The edit basis lacks: " + String.join(", ", missing));
            this.missing = List.copyOf(missing);
        }

        /** Answers the targets whose versions were not supplied. */
        public List<String> missing() {
            return missing;
        }
    }

    private static String first(final List<String> ids) {
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("A refusal must name an item");
        }
        return ids.getFirst();
    }

    /** The store moved since the revision a save was checked against. */
    public static final class StaleRevision extends StoreException {
        private static final long serialVersionUID = 1L;

        private final String current;

        private final @Nullable String changed;

        /**
         * Names the revision the store holds now.
         *
         * @param current the current revision
         */
        public StaleRevision(final String current) {
            super(current, "The planning changed since it was shown");
            this.current = current;
            this.changed = null;
        }

        /**
         * Names the revision the store holds now and the item found changed.
         *
         * @param current the current revision
         * @param changed the story or issue found changed, by its id
         */
        public StaleRevision(final String current, final String changed) {
            super(current, "The planning changed since it was shown: " + changed + " changed");
            this.current = current;
            this.changed = changed;
        }

        /**
         * Answers the item found changed.
         *
         * @return its id, or null when the revision alone differed
         */
        public @Nullable String changed() {
            return changed;
        }

        /**
         * Answers the revision the store holds now.
         *
         * @return the current revision
         */
        public String current() {
            return current;
        }
    }

    /** An item that cannot be written in its repository. */
    public static final class NotSavable extends StoreException {
        private static final long serialVersionUID = 1L;

        private final String field;

        private final String issue;

        /**
         * Names the item and why.
         *
         * @param item the story's or the issue's id
         * @param reason why it cannot be written
         */
        public NotSavable(final String item, final String reason) {
            this(item, reason, "");
        }

        /**
         * Names the item, why, and the field of the request whose value the store cannot keep.
         *
         * @param item the story's or the issue's id, or empty for a new one
         * @param reason why it cannot be written
         * @param field the request's field, such as {@code mustBeTrue}, or empty when it is about
         *     none
         */
        public NotSavable(final String item, final String reason, final String field) {
            this(item, reason, field, "");
        }

        /**
         * Names the item, why, the field, and the one issue of several that is why.
         *
         * @param item the story's or the issue's id, or empty for a new one
         * @param reason why it cannot be written
         * @param field the request's field, or empty when it is about none
         * @param issue the issue that is why, or empty when it is the item itself
         */
        public NotSavable(
                final String item, final String reason, final String field, final String issue) {
            super(item, reason);
            this.field = field;
            this.issue = issue;
        }

        /**
         * The one issue of several that is why.
         *
         * @return its id, or empty when it is the item itself
         */
        public String issue() {
            return issue;
        }

        /**
         * The field of the request whose value the store cannot keep.
         *
         * @return its name, or empty when the refusal is about none
         */
        public String field() {
            return field;
        }
    }

    /** An issue a new story would take that another story holds already. */
    public static final class InStory extends StoreException {
        private static final long serialVersionUID = 1L;

        private final String story;

        private final String field;

        /**
         * Names the issue, the story holding it and the field of the request that named it.
         *
         * @param issue the issue's id
         * @param story the story's id on the board, or empty when neither is known
         * @param field the field of the request that named the issue, such as {@code existing[0]}
         */
        public InStory(final String issue, final String story, final String field) {
            super(
                    issue,
                    "The issue "
                            + issue
                            + (story.isEmpty() ? " has a story already" : " belongs to " + story)
                            + "; an issue has one story.");
            this.story = story;
            this.field = field;
        }

        /**
         * Answers the story holding the issue.
         *
         * @return its id or reference, or empty when neither is known
         */
        public String story() {
            return story;
        }

        /**
         * Answers the field of the request that named the issue.
         *
         * @return the field
         */
        public String field() {
            return field;
        }
    }

    /** Another save or a check held the project longer than a save waits. */
    public static final class Busy extends StoreException {
        private static final long serialVersionUID = 1L;

        /**
         * Names the project's own repository.
         *
         * @param repository the repository's name
         */
        public Busy(final String repository) {
            this(repository, null);
        }

        /** When the planner sends the save itself, or null for a project busy with another save. */
        private final @Nullable Instant until;

        /**
         * Names the project's own repository and, for a save the tracker turned away for its rate
         * limit, the time the planner sends it itself.
         *
         * @param repository the repository's name
         * @param until when the planner sends the save again, or null for a project busy with
         *     another save or check
         */
        public Busy(final String repository, final @Nullable Instant until) {
            super(
                    repository,
                    until == null
                            ? "The project is busy with another save or check"
                            : "The tracker limited this save; the planner sends it again after "
                                    + until.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                                    + ".");
            this.until =
                    until == null ? null : until.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        }

        /**
         * Answers when the planner sends the save itself.
         *
         * @return the time, in whole seconds, or null for a project busy with another save
         */
        public @Nullable Instant until() {
            return until;
        }
    }

    /**
     * The store reads the project's board whole and holds no board to answer from yet; the read
     * goes on, and a call after it ends gets the board.
     */
    public static final class Loading extends StoreException {
        private static final long serialVersionUID = 1L;

        /**
         * How far the read has come; a record of plain values, so the refusal stays serializable.
         */
        private final transient ReadProgress progress;

        /**
         * Names the project's own repository and how far the read has come.
         *
         * @param repository the repository's name
         * @param progress how far the read has come
         */
        public Loading(final String repository, final ReadProgress progress) {
            super(repository, words(progress));
            this.progress = progress;
        }

        /**
         * Answers how far the read had come when the call was answered.
         *
         * @return the read's progress
         */
        public ReadProgress progress() {
            return progress;
        }

        private static String words(final ReadProgress progress) {
            final java.text.NumberFormat counts =
                    java.text.NumberFormat.getIntegerInstance(java.util.Locale.US);
            final Integer total = progress.total();
            return "Loading the planning from "
                    + progress.from()
                    + ": "
                    + counts.format(progress.read())
                    + (total == null ? "" : " of " + counts.format(total))
                    + " entries";
        }
    }

    /**
     * The Porelo-Vault the person's forge token is kept in is locked, so nothing that needs the
     * tracker can be done until it is opened; the board last read is still served.
     */
    public static final class VaultLocked extends StoreException {
        private static final long serialVersionUID = 1L;

        /**
         * The fault a store's board carries while the vault is locked, so the window is told with
         * the board and the board's answer says {@code vaultLocked}.
         */
        public static final String FAULT =
                "The Porelo-Vault is locked: this is the board last read, and nothing is saved until"
                        + " it is open.";

        /**
         * Names the forge's address the token was asked for, never a token.
         *
         * @param address the forge's address the token was asked for
         */
        public VaultLocked(final String address) {
            super(address, "The Porelo-Vault is locked; open it to reach " + address);
        }
    }

    /** A save whose later repository failed after earlier ones were pushed. */
    public static final class PartlySaved extends StoreException {
        private static final long serialVersionUID = 1L;

        private final java.util.List<String> pushed;

        private final java.util.List<String> issues;

        private final boolean unforced;

        /** Whether all the person asked for stands, and only what follows from it does not. */
        private final boolean follows;

        private final String saved;

        private final java.util.List<String> left;

        /**
         * Names what was pushed and what failed.
         *
         * @param failed the repository that failed
         * @param pushed the repositories already pushed, in order
         * @param reason why it failed
         */
        public PartlySaved(
                final String failed, final java.util.List<String> pushed, final String reason) {
            this(failed, pushed, java.util.List.of(), reason);
        }

        /**
         * Names what was pushed, the issues that stand, and what failed.
         *
         * @param failed the repository that failed
         * @param pushed the repositories already pushed, in order
         * @param issues the issues that stand, each as {@code id=state}, or its id alone when the
         *     write names no state
         * @param reason why it failed
         */
        public PartlySaved(
                final String failed,
                final java.util.List<String> pushed,
                final java.util.List<String> issues,
                final String reason) {
            this(failed, pushed, issues, reason, java.util.List.of(), false, false);
        }

        private PartlySaved(
                final String repository,
                final java.util.List<String> pushed,
                final java.util.List<String> issues,
                final String saved,
                final java.util.List<String> left,
                final boolean unforced,
                final boolean follows) {
            super(
                    repository,
                    left.isEmpty()
                            ? saved
                            : saved + " Not saved: " + String.join(", ", left) + ".");
            this.pushed = java.util.List.copyOf(pushed);
            this.issues = java.util.List.copyOf(issues);
            this.saved = saved;
            this.left = java.util.List.copyOf(left);
            this.unforced = unforced;
            this.follows = follows;
        }

        /**
         * A save every write of which stands, but which a power cut may still undo.
         *
         * @param repository the repository that holds the items
         * @param pushed the items' repositories, in order
         * @param issues the ids of the items that stand
         * @param reason what the person is told
         * @return the failure
         */
        public static PartlySaved unforced(
                final String repository,
                final java.util.List<String> pushed,
                final java.util.List<String> issues,
                final String reason) {
            return new PartlySaved(
                    repository, pushed, issues, reason, java.util.List.of(), true, false);
        }

        /**
         * A save all of which stands, while the tracker did not write what follows from it.
         *
         * @param issues the ids of the items that stand
         * @param reason what the person is told
         * @return the failure
         */
        public static PartlySaved following(
                final java.util.List<String> issues, final String reason) {
            return new PartlySaved(
                    "", java.util.List.of(), issues, reason, java.util.List.of(), false, true);
        }

        /**
         * A save that stopped after a write that stands, but which a power cut may still undo.
         *
         * @param failed the repository of what was not saved
         * @param pushed the repositories of what stands, in order
         * @param issues the ids of the items that stand
         * @param saved the sentence on what stands
         * @param left what was not saved, in words
         * @param cause the failure it stopped at
         * @return the failure, whose message names both
         */
        public static PartlySaved stopped(
                final String failed,
                final java.util.List<String> pushed,
                final java.util.List<String> issues,
                final String saved,
                final java.util.List<String> left,
                final PartlySaved cause) {
            final PartlySaved partly =
                    new PartlySaved(failed, pushed, issues, saved, left, true, false);
            partly.initCause(cause);
            return partly;
        }

        /**
         * Whether the save ended at a write that stands but may not last, as {@link #unforced} and
         * {@link #stopped} make it.
         *
         * @return false for a save a repository refused
         */
        public boolean mayNotLast() {
            return unforced;
        }

        /**
         * The sentence on what stands, without what was not saved.
         *
         * @return the sentence
         */
        public String saved() {
            return saved;
        }

        /**
         * What was not saved after a write that may not last.
         *
         * @return it in words, empty when nothing was left
         */
        public java.util.List<String> left() {
            return left;
        }

        /**
         * Says that something stands, but that a power cut may still undo it.
         *
         * @param what what stands, joined with commas; empty for the save itself
         * @return the sentence
         */
        public static String mayBeLost(final java.util.List<String> what) {
            return (what.isEmpty() ? "The save" : String.join(", ", what))
                    + (what.size() > 1 ? " are saved" : " is saved")
                    + ", but could be lost if the power fails now, since the disk did not confirm"
                    + " it.";
        }

        /**
         * Whether every write of the save stands, so no repository is to be named as failed.
         *
         * @return true for a save that only may not last, or that only lacks what follows from it
         */
        public boolean whole() {
            return follows || unforced && left.isEmpty();
        }

        /**
         * Answers the issues that stand.
         *
         * @return each as {@code id=state} or its id alone, in the order written
         */
        public java.util.List<String> issues() {
            return issues;
        }

        /**
         * Answers the repositories already pushed.
         *
         * @return their names, in order
         */
        public java.util.List<String> pushed() {
            return pushed;
        }
    }

    /**
     * The tracker, read back after a write of an item's labels, does not carry the topic labels
     * asked, as a tracker may drop them without an error for an account that may not set them; what
     * else the write saved stands.
     */
    public static final class LabelsNotKept extends StoreException {
        private static final long serialVersionUID = 1L;

        private final String item;

        /**
         * Names the repository and the item.
         *
         * @param repository the item's repository
         * @param item the story's or the issue's id
         */
        public LabelsNotKept(final String repository, final String item) {
            super(repository, "The tracker did not keep the labels asked.");
            this.item = item;
        }

        /**
         * Answers the item whose labels were not kept.
         *
         * @return the story's or the issue's id
         */
        public String item() {
            return item;
        }
    }

    /**
     * The planner itself failed before anything of the call was written, such as a rule or a plan
     * that broke: no refusal of the tracker, so the window is told an internal error, and the fault
     * is kept as the cause for the planner's log alone, since its words may name what the call
     * carried.
     */
    public static final class Fault extends StoreException {
        private static final long serialVersionUID = 1L;

        /**
         * Names the repository and keeps the fault as the cause.
         *
         * @param repository the repository the call was about, the project's own for a project-wide
         *     call
         * @param fault what the planner threw
         */
        public Fault(final String repository, final Throwable fault) {
            super(Ids.name(repository), FaultWords.TEXT);
            initCause(fault);
        }
    }
}
