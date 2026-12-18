package org.fuin.porelo.planner.app;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.app.answers.EditSaved;
import org.fuin.porelo.planner.app.answers.SaveEnding;
import org.fuin.porelo.planner.core.Operation;
import org.fuin.porelo.planner.core.Targets;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WrittenVersions;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Touched;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The list of the saves a project's outbox keeps for the person, and the resend and the drop of
 * one, each a whole use case: the project's lock, the check that the save is held, the store's
 * write and the windows told of it. It knows no HTTP; every refusal is the core's or the store's.
 */
@Service
public class HeldSavesService {

    private static final Logger LOG = LoggerFactory.getLogger(HeldSavesService.class);

    /** Why the held saves cannot be told yet: they are told against a board. */
    private static final String NOT_READ = "the project's board is not read yet";

    private final Projects projects;

    private final ChangesRegistry changes;

    private final HeldSavesOf held;

    /**
     * Makes the service.
     *
     * @param projects the projects the planner plans
     * @param changes tells a followed project's windows of a resend or a drop
     * @param held gives each project the saves its outbox keeps
     */
    public HeldSavesService(
            final Projects projects, final ChangesRegistry changes, final HeldSavesOf held) {
        this.projects = projects;
        this.changes = changes;
        this.held = held;
    }

    /**
     * Reads the held lines against the board the project's store holds, as the changes stream's
     * frames tell them, without settling or writing them; it starts no read of the board.
     *
     * @param name the project's checked name
     * @return the ordered held lines
     * @throws WorkRefusal WorkRecordUnavailable while the store holds no board yet
     */
    public List<org.fuin.porelo.planner.app.answers.HeldSave> list(final String name) {
        final PlanningStore store = projects.store(name);
        if (store.held().isEmpty()) {
            throw WorkRefusal.recordUnavailable(name, NOT_READ);
        }
        final Board board;
        try {
            board = store.board();
        } catch (final StoreException.Loading loading) {
            // The board held a moment ago was dropped; the next board's frame tells the list.
            throw WorkRefusal.recordUnavailable(name, NOT_READ);
        }
        return HeldSaveLines.answers(name, held.of(name), board, store.boardReadAt(board));
    }

    /**
     * Sends a resendable held save again: a window's through the project's runner, a run's through
     * its run. Of a line of folded saves the newest is sent, once, and the others are dropped once
     * it is written.
     *
     * @param name the project's checked name
     * @param id the held save's checked id
     * @return the board's revision once the group is written, and the versions it vouches for
     */
    public EditSaved resend(final String name, final String id) {
        final Projects.Given given = projects.given(name);
        final PlanningStore store = given.store();
        final HeldSaves saves = held.of(name);
        try {
            held(name, saves, id);
            final List<String> line = HeldSaveLines.line(name, saves, id);
            final String newest = line.getLast();
            final CommandOutbox.Group group = held(name, saves, newest);
            if (group.earlier()) {
                throw WorkRefusal.saveFromElsewhere(
                        newest, group.source().repository(), group.source().branch());
            }
            if (HeldSaveLines.refusedForContent(group)) {
                // Sent again it would be refused for the same content; it is held to be dropped.
                throw new StoreException.NotSavable(
                        group.commands().getFirst().target(),
                        "the planner refused this save for what it would write; drop it");
            }
            final Board board;
            final Map<String, String> known;
            if (!group.story().isEmpty()) {
                if (!saves.runs().resavable(group.story(), newest)) {
                    throw WorkRefusal.saveOfRun(newest);
                }
                board = saves.runs().resave(group.story(), newest);
                // The run answers a board read after its save, not the save's own: no version
                // of it is vouched for.
                known = Map.of();
            } else {
                final BoardService.Saved saved =
                        given.work()
                                .gate()
                                .inTurn(
                                        on ->
                                                Touched.restored(
                                                        OutboxStates.unwritten(group.commands()),
                                                        on),
                                        gate ->
                                                gate.aloneAfter(
                                                        now ->
                                                                Touched.by(
                                                                        OutboxStates.unwritten(
                                                                                group.commands()),
                                                                        now),
                                                        () -> {
                                                            final Board before = store.board();
                                                            final var done =
                                                                    CommandGroups.done(
                                                                            lost(
                                                                                    name,
                                                                                    saves,
                                                                                    newest,
                                                                                    () ->
                                                                                            saves
                                                                                                    .resend(
                                                                                                            newest)),
                                                                            store);
                                                            final @Nullable Board read =
                                                                    done.board();
                                                            return new BoardService.Saved(
                                                                    read == null
                                                                            ? store.board()
                                                                            : read,
                                                                    read == null
                                                                            ? Map.of()
                                                                            : versions(
                                                                                    before, read,
                                                                                    group, done));
                                                        }));
                board = saved.board();
                known = saved.versions();
            }
            // Written once: the saves folded into its line would write the same again. One the
            // outbox refuses to drop stays held, a line of its own; the write stands.
            dropped(name, saves, line.subList(0, line.size() - 1), true);
            LOG.info(
                    "Resent the held save {} of project {} as revision {}, dropping {} folded"
                            + " into it",
                    LogText.of(newest),
                    LogText.of(name),
                    LogText.of(board.revision().value()),
                    line.size() - 1);
            return new EditSaved(board.revision().value(), known);
        } finally {
            changes.saved(name, given);
        }
    }

    /**
     * Removes a held save from the project's outbox, writing nothing to the store, with every save
     * folded into its line.
     *
     * @param name the project's checked name
     * @param id the held save's checked id
     */
    public void drop(final String name, final String id) {
        projects.store(name);
        final HeldSaves saves = held.of(name);
        try {
            final CommandOutbox.Group group = held(name, saves, id);
            final List<String> line = HeldSaveLines.line(name, saves, id);
            lost(
                    name,
                    saves,
                    id,
                    () -> {
                        saves.drop(id);
                        return id;
                    });
            dropped(name, saves, line.stream().filter(each -> !each.equals(id)).toList(), false);
            LOG.info(
                    "Dropped the held save {} of project {} with the targets {}",
                    LogText.of(id),
                    LogText.of(name),
                    LogText.of(
                            group.commands().stream()
                                    .map(CommandOutbox.Told::target)
                                    .collect(Collectors.joining(", "))));
        } finally {
            changes.saved(name);
        }
    }

    /**
     * The versions of the targets of the commands resent and of the ids a resumed create made, read
     * from the board the resend returned. The resend names no versions seen, so a story that holds
     * one of them and is no target is left out, and so is anything another writer changed.
     */
    private static Map<String, String> versions(
            final Board before,
            final Board after,
            final CommandOutbox.Group group,
            final CommandOutcome.Done done) {
        final Set<String> ids = new java.util.LinkedHashSet<>();
        for (final CommandOutbox.Told command : group.commands()) {
            if (!Set.of("comment", "correctLabels").contains(command.kind())) {
                ids.add(command.target());
            }
            if (command.kind().equals("storyIssues")) {
                ids.addAll(
                        Targets.of(
                                before,
                                new Operation.SetStoryIssues(
                                        command.target(), command.changes().ids())));
            } else if (command.kind().equals("createStory")) {
                ids.addAll(command.changes().ids());
            }
            final CommandOutcome.@Nullable Created made = done.created().get(command.id());
            if (made != null) {
                ids.add(made.item());
                ids.addAll(made.issues());
            }
        }
        return WrittenVersions.of(before, after, ids, Basis.none());
    }

    /**
     * Drops the saves folded into a line beside the one resent or dropped; one another call took
     * meanwhile is left to it. The outbox's refusal of a drop is answered, those dropped before it
     * staying dropped; after a resend, whose write stands, it is only logged.
     *
     * @param project the project's name
     * @param saves the project's held saves
     * @param folded the saves to drop
     * @param written whether the line's newest was written, so a refusal is logged, not answered
     */
    private static void dropped(
            final String project,
            final HeldSaves saves,
            final List<String> folded,
            final boolean written) {
        for (final String other : folded) {
            try {
                saves.drop(other);
            } catch (final IllegalStateException taken) {
                LOG.info(
                        "The save {} folded beside another of project {} was taken meanwhile: {}",
                        LogText.of(other),
                        LogText.of(project),
                        LogText.of(String.valueOf(taken.getMessage())));
            } catch (final StoreException refused) {
                if (!written) {
                    throw refused;
                }
                LOG.warn(
                        "The save {} folded beside one written of project {} stays held: {}",
                        LogText.of(other),
                        LogText.of(project),
                        LogText.of(String.valueOf(refused.getMessage())));
            }
        }
    }

    /**
     * Answers where a save stands: queued, being written, written whole with the revision it left,
     * or held for the person with the reason its held-save list gives it.
     *
     * @param name the project's checked name
     * @param id the save's checked id
     * @return its state
     * @throws WorkRefusal NoSuchSave for a save the outbox keeps no more, or never took
     */
    public org.fuin.porelo.planner.app.answers.SaveState state(final String name, final String id) {
        final PlanningStore store = projects.given(name).store();
        final HeldSaves saves = held.of(name);
        final java.util.Optional<CommandOutbox.Group> pending =
                saves.groups().stream().filter(each -> each.id().equals(id)).findFirst();
        if (pending.isPresent()) {
            final CommandOutbox.Group group = pending.get();
            final List<String> items =
                    named(
                            group.commands().stream()
                                    .map(CommandOutbox.Told::target)
                                    .distinct()
                                    .toList());
            if (HeldSaveLines.stopped(group)) {
                final HeldSaveLines.Stands stands = stands(store, saves, group);
                return new org.fuin.porelo.planner.app.answers.SaveState(
                        id,
                        org.fuin.porelo.planner.app.answers.SaveState.StateEnum.HELD,
                        stands.ending(),
                        null,
                        stands.reason(),
                        null,
                        items);
            }
            final boolean written =
                    group.commands().stream().allMatch(t -> t.state() == CommandOutbox.State.DONE);
            if (!written) {
                return new org.fuin.porelo.planner.app.answers.SaveState(
                        id,
                        HeldSaveLines.saving(group)
                                ? org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVING
                                : org.fuin.porelo.planner.app.answers.SaveState.StateEnum.QUEUED,
                        saves.waits(id) ? SaveEnding.NOT_SENT : null,
                        null,
                        null,
                        null,
                        items);
            }
        }
        final java.util.Optional<HeldSaves.Stopped> refused = saves.stopped(id);
        if (refused.isPresent()) {
            final org.fuin.porelo.planner.core.work.SaveFailure why = refused.get().why();
            return new org.fuin.porelo.planner.app.answers.SaveState(
                    id,
                    org.fuin.porelo.planner.app.answers.SaveState.StateEnum.HELD,
                    // Told as refused, its caller would send again what may stand.
                    refused.get().sure() ? SaveEnding.REFUSED : null,
                    null,
                    HeldReasons.of(
                            why.name(), HeldSaveLines.clean(why.subject()), refused.get().thrown()),
                    null,
                    refused.get().items());
        }
        java.util.Optional<CommandOutbox.Saved> kept = saves.written(id);
        if (kept.filter(saved -> !saved.revision().isEmpty()).isEmpty()) {
            // Written and gone from the pending groups, but not kept yet with the revision it
            // left: still saving while the worker is on it.
            final java.util.Optional<List<String>> working = saves.working(id);
            if (working.isPresent()) {
                return new org.fuin.porelo.planner.app.answers.SaveState(
                        id,
                        org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVING,
                        null,
                        null,
                        null,
                        null,
                        working.get());
            }
            // The worker kept it written between the two reads: read once more before telling.
            kept = saves.written(id);
            if (kept.isEmpty()) {
                return byKey(name, id, saves);
            }
        }
        final CommandOutbox.Saved saved = kept.get();
        return new org.fuin.porelo.planner.app.answers.SaveState(
                id,
                org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVED,
                saved.note() == CommandOutbox.Note.NEEDLESS
                        ? SaveEnding.NEEDLESS
                        : SaveEnding.SAVED,
                saved.revision().isEmpty() ? null : saved.revision(),
                null,
                note(saved.note()),
                named(saved.items()));
    }

    /** How a held group stands beside the board the store holds, read from no tracker. */
    private static HeldSaveLines.Stands stands(
            final PlanningStore store, final HeldSaves saves, final CommandOutbox.Group group) {
        if (UnknownOutcomes.judgeable(group).isPresent() && store.held().isPresent()) {
            try {
                final Board board = store.board();
                return HeldSaveLines.stands(saves, group, board, store.boardReadAt(board));
            } catch (final StoreException unread) {
                // The board held a moment ago was dropped: told as before any board judged it.
                LOG.debug("No board tells how the save stands", unread);
            }
        }
        return HeldSaveLines.stands(saves, group, null, java.util.Optional.empty());
    }

    /** Which of a key's groups tells it first: what may be written, then what a person decides. */
    private static final List<SaveEnding> FIRST =
            List.of(SaveEnding.UNKNOWN, SaveEnding.HELD, SaveEnding.REFUSED);

    /**
     * Answers where the save of a caller's key stands: while its call runs it is saving, then it is
     * what its groups are together, and one whose groups left tells its answer alone.
     */
    private org.fuin.porelo.planner.app.answers.SaveState byKey(
            final String name, final String key, final HeldSaves saves) {
        final @Nullable KeptKeys keys = saves.keys();
        final KeptKeys.@Nullable Kept kept = keys == null ? null : keys.kept(key).orElse(null);
        if (keys == null || kept == null) {
            throw switch (keys == null ? KeptKeys.Absent.UNKNOWN : keys.absent(key)) {
                case NEVER -> WorkRefusal.neverTaken(key);
                case LEFT -> WorkRefusal.noLongerKept(key);
                case UNKNOWN -> WorkRefusal.saveNotTold(key);
            };
        }
        if (keys.runs(key)) {
            return stands(
                    key,
                    org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVING,
                    null,
                    null,
                    null,
                    List.of());
        }
        final java.util.Set<String> items = new java.util.LinkedHashSet<>();
        final List<org.fuin.porelo.planner.app.answers.SaveState> each =
                new java.util.ArrayList<>();
        for (final String group : kept.groups()) {
            if (group.equals(key)) {
                continue;
            }
            try {
                each.add(state(name, group));
            } catch (final WorkRefusal gone) {
                // Dropped by a person or let go since: the others and the answer tell the rest.
            }
        }
        each.forEach(one -> items.addAll(one.items()));
        final @Nullable String left = each.isEmpty() ? null : each.getLast().revision();
        each.sort(
                java.util.Comparator.comparingInt(
                        one ->
                                one.ending() == null || !FIRST.contains(one.ending())
                                        ? FIRST.size()
                                        : FIRST.indexOf(one.ending())));
        for (final org.fuin.porelo.planner.app.answers.SaveState.StateEnum open :
                List.of(
                        org.fuin.porelo.planner.app.answers.SaveState.StateEnum.HELD,
                        org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVING,
                        org.fuin.porelo.planner.app.answers.SaveState.StateEnum.QUEUED)) {
            for (final org.fuin.porelo.planner.app.answers.SaveState one : each) {
                if (one.state() == open) {
                    return stands(key, open, one.ending(), null, one.reason(), List.copyOf(items));
                }
            }
        }
        if (!kept.answered() && kept.groups().isEmpty()) {
            // The planner stopped before the call handed anything on.
            throw WorkRefusal.neverTaken(key);
        }
        if (each.size() < kept.groups().size()) {
            // Written long ago or dropped by the person: no trace is left that tells which.
            throw kept.answered() ? WorkRefusal.noLongerKept(key) : WorkRefusal.saveNotTold(key);
        }
        return stands(
                key,
                org.fuin.porelo.planner.app.answers.SaveState.StateEnum.SAVED,
                each.stream().anyMatch(one -> one.ending() == SaveEnding.SAVED) || each.isEmpty()
                        ? SaveEnding.SAVED
                        : SaveEnding.NEEDLESS,
                left,
                null,
                List.copyOf(items));
    }

    private static org.fuin.porelo.planner.app.answers.SaveState stands(
            final String key,
            final org.fuin.porelo.planner.app.answers.SaveState.StateEnum state,
            final @Nullable SaveEnding ending,
            final @Nullable String revision,
            final @Nullable String reason,
            final List<String> items) {
        return new org.fuin.porelo.planner.app.answers.SaveState(
                key, state, ending, revision, reason, null, items);
    }

    /** The items that have an id; what a save makes has none yet when it is kept. */
    private static List<String> named(final List<String> items) {
        return items.stream().filter(item -> !item.isEmpty()).toList();
    }

    /** Fixed words for the person on how the planner itself ended a save, none for no note. */
    static final String FOUND_WRITTEN =
            "The tracker did not say whether the save was written; the planner found it written"
                    + " there.";

    /** Fixed words for a save the planner sent again on its own and saw written. */
    static final String SENT_AGAIN =
            "The tracker did not say whether the save was written; the planner sent it again on"
                    + " its own, and it was written.";

    /** Fixed words for a held save that left on its own, with nothing of it left to write. */
    static final String NOT_NEEDED =
            "Nothing of the save was left to write: the board shows it already, or a later change"
                    + " replaced it.";

    private static @Nullable String note(final CommandOutbox.Note note) {
        return switch (note) {
            case NONE -> null;
            case FOUND -> FOUND_WRITTEN;
            case RESENT -> SENT_AGAIN;
            case NEEDLESS -> NOT_NEEDED;
        };
    }

    /** The group of the id, when it is refused or held. */
    private static CommandOutbox.Group held(
            final String project, final HeldSaves saves, final String id) {
        final CommandOutbox.Group group =
                saves.groups().stream()
                        .filter(each -> each.id().equals(id))
                        .findFirst()
                        .orElseThrow(() -> WorkRefusal.noSuchSave(project, id));
        if (!HeldSaveLines.stopped(group)) {
            throw WorkRefusal.saveNotHeld(id);
        }
        return group;
    }

    /**
     * Runs a call the outbox may refuse for a group another call took meanwhile: refused as gone
     * when the outbox holds it no longer, as not held otherwise.
     */
    private static <T> T lost(
            final String project,
            final HeldSaves saves,
            final String id,
            final java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (final IllegalStateException taken) {
            final boolean holds = saves.groups().stream().anyMatch(each -> each.id().equals(id));
            LOG.info(
                    "The save {} of project {} was taken meanwhile: {}",
                    LogText.of(id),
                    LogText.of(project),
                    LogText.of(String.valueOf(taken.getMessage())));
            throw holds ? WorkRefusal.saveNotHeld(id) : WorkRefusal.noSuchSave(project, id);
        }
    }
}
