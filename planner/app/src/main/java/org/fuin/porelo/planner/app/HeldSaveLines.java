package org.fuin.porelo.planner.app;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.fuin.porelo.planner.app.answers.HeldAnswer;
import org.fuin.porelo.planner.app.answers.HeldChange;
import org.fuin.porelo.planner.app.answers.HeldCommand;
import org.fuin.porelo.planner.app.answers.HeldCreate;
import org.fuin.porelo.planner.app.answers.HeldOutcome;
import org.fuin.porelo.planner.app.answers.HeldSave;
import org.fuin.porelo.planner.app.answers.HeldTry;
import org.fuin.porelo.planner.app.answers.SaveEnding;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Writes;
import org.fuin.porelo.planner.store.git.LogText;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The saves a project's outbox keeps for the person as the lines of its held-save list, and the
 * saves of its queue as the board's pending saves: which groups are held, which fold into one line,
 * and how each is told within the contract's bounds. It knows no HTTP.
 */
final class HeldSaveLines {

    private static final Logger LOG = LoggerFactory.getLogger(HeldSaveLines.class);

    /** The most groups the held-save list carries. */
    static final int MOST_GROUPS = 100;

    /** The most commands one group carries in the held-save list. */
    static final int MOST_COMMANDS = 200;

    /** The most changes one group carries in the held-save list. */
    static final int MOST_CHANGES = 2000;

    /** The most saves one line folds; a further one starts a line of its own. */
    static final int MOST_SAVES = 1000;

    /** The most tries a held save carries, its newest. */
    static final int MOST_TRIES = 1000;

    /**
     * The most UTF-16 units a reason's subject holds, so every reader counts the bound of a subject
     * and of the sentence naming it alike, however it counts characters.
     */
    private static final int MOST_SUBJECT = 256;

    /** The most characters a source's repository holds in the held-save list. */
    private static final int MOST_REPOSITORY = 4096;

    /** The most characters a source's branch holds in the held-save list. */
    private static final int MOST_BRANCH = 255;

    private static final String UUID =
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    private static final Pattern SAVE = Pattern.compile(UUID);

    private static final Pattern COMMAND = Pattern.compile(UUID + "/[0-9]{1,3}");

    private static final Pattern FIELD = Pattern.compile("[a-z][A-Za-z]{0,63}");

    private static final Pattern TARGET =
            Pattern.compile(
                    "(?!.*\\.\\.)[a-z0-9][a-z0-9._-]{0,99}|ST[0-9]{1,5}|[A-Z]{1,4}[0-9]{1,5}(\\.[0-9]{1,3})?"
                            + "|(?![^#]*\\.\\.)[a-z0-9][a-z0-9._-]{0,99}#[1-9][0-9]{0,8}");

    /** The kinds that make a new item in a repository the outbox names as its source does. */
    private static final Set<HeldCommand.KindEnum> CREATES =
            Set.of(
                    HeldCommand.KindEnum.CREATE_ISSUE,
                    HeldCommand.KindEnum.CREATE_IDEA,
                    HeldCommand.KindEnum.CREATE_STORY);

    /** The board's kind of each of the outbox's kinds. */
    private static final Map<String, HeldCommand.KindEnum> KINDS =
            Map.ofEntries(
                    Map.entry("write", HeldCommand.KindEnum.WRITE),
                    Map.entry("fields", HeldCommand.KindEnum.SET_FIELDS),
                    Map.entry("text", HeldCommand.KindEnum.SET_TEXT),
                    Map.entry("blockers", HeldCommand.KindEnum.SET_BLOCKERS),
                    Map.entry("storyIssues", HeldCommand.KindEnum.SET_STORY_ISSUES),
                    // A stage's result moves its issue, as a write does.
                    Map.entry(CommandOutbox.RESULT_KIND, HeldCommand.KindEnum.WRITE),
                    Map.entry("labels", HeldCommand.KindEnum.CORRECT_LABELS),
                    Map.entry("comment", HeldCommand.KindEnum.COMMENT),
                    Map.entry("createIssue", HeldCommand.KindEnum.CREATE_ISSUE),
                    Map.entry("createIdea", HeldCommand.KindEnum.CREATE_IDEA),
                    Map.entry("createStory", HeldCommand.KindEnum.CREATE_STORY),
                    Map.entry("addUnlisted", HeldCommand.KindEnum.ADD_UNLISTED));

    private static final Set<CommandOutbox.State> STOPPED =
            EnumSet.of(CommandOutbox.State.REFUSED, CommandOutbox.State.HELD);

    private static final Set<CommandOutbox.State> GOING =
            EnumSet.of(CommandOutbox.State.QUEUED, CommandOutbox.State.IN_FLIGHT);

    /** The most saves of a project's queue the board carries, as the description bounds them. */
    static final int MOST_PENDING = 1000;

    private HeldSaveLines() {}

    /**
     * Whether a text is a held save's id as the outbox gives it.
     *
     * @param id the text
     * @return whether it is a save's id
     */
    static boolean names(final String id) {
        return SAVE.matcher(id).matches();
    }

    /**
     * The saves a project's outbox keeps for the person, as the held-save list carries them: each
     * group refused or held and none of its commands queued or under way, this source's first.
     * Groups that change one field of one item to one value from one run, earlier save, repository
     * and branch fold into one line, told by its newest. A group the board cannot tell as described
     * is left out and logged, never told otherwise.
     *
     * @param project the project's name, for the log
     * @param saves the project's held saves
     * @param board the board they are shown beside, whose values tell what each would change
     * @param readAt when that board was read, or empty when its store tells no time
     * @return at most {@value #MOST_GROUPS} lines
     */
    static List<HeldSave> answers(
            final String project,
            final HeldSaves saves,
            final Board board,
            final Optional<java.time.Instant> readAt) {
        final List<HeldSave> answers = new ArrayList<>();
        int left = 0;
        for (final Line line : lines(project, saves, board, readAt, true)) {
            if (answers.size() == MOST_GROUPS) {
                left++;
                continue;
            }
            answers.add(line.told());
        }
        if (left > 0) {
            LOG.warn(
                    "Project {} keeps {} held saves more than its held-save list carries",
                    LogText.of(project),
                    left);
        }
        return List.copyOf(answers);
    }

    /**
     * How many lines the held-save list carries for a project, from its outbox alone, reading no
     * board: the groups held are folded and checked as {@link #answers} folds and checks them, and
     * what a group would change is told by its commands alone. Neither folding nor the checks of a
     * line use a value of the board, so the count is the size of {@link #answers} for any board. A
     * group left out is not logged here, since the list of projects is asked on a timer; the
     * held-save list logs it.
     *
     * @param project the project's name, for the log
     * @param saves the project's held saves
     * @return at most {@value #MOST_GROUPS}
     */
    static int count(final String project, final HeldSaves saves) {
        return Math.min(MOST_GROUPS, lines(project, saves, null, Optional.empty(), false).size());
    }

    /**
     * The saves of a project's queue not yet ended, as the board carries them, oldest first: each
     * group of this source none of whose commands is refused or held and one of which waits or is
     * under way, being written while one is under way, with what its commands not yet written would
     * change in the lines the held saves carry. A group whose changes the board cannot tell as
     * described is told with none.
     *
     * @param saves the project's held saves
     * @param board the board they are shown beside
     * @param readAt when that board was read, or empty when its store tells no time
     * @return at most {@value #MOST_PENDING} saves
     */
    static List<org.fuin.porelo.planner.app.answers.PendingSave> pending(
            final HeldSaves saves, final Board board, final Optional<java.time.Instant> readAt) {
        final List<org.fuin.porelo.planner.app.answers.PendingSave> pending = new ArrayList<>();
        for (final CommandOutbox.Group group : saves.groups()) {
            if (pending.size() == MOST_PENDING) {
                break;
            }
            if (group.earlier() || stopped(group)) {
                continue;
            }
            final boolean saving = saving(group);
            final boolean waits =
                    group.commands().stream()
                            .anyMatch(t -> t.state() == CommandOutbox.State.QUEUED);
            if (!waits
                    && group.commands().stream()
                            .noneMatch(t -> t.state() == CommandOutbox.State.IN_FLIGHT)) {
                continue;
            }
            List<HeldChange> changes = new ArrayList<>();
            for (final CommandOutbox.Told told : group.commands()) {
                if (told.state() != CommandOutbox.State.DONE) {
                    changes.addAll(HeldChanges.of(told, board, readAt));
                }
            }
            if (changes.size() > MOST_CHANGES
                    || changes.stream()
                            .anyMatch(
                                    c ->
                                            !TARGET.matcher(c.target()).matches()
                                                    || !FIELD.matcher(c.field()).matches())) {
                changes = List.of();
            }
            pending.add(
                    new org.fuin.porelo.planner.app.answers.PendingSave(
                            group.id(),
                            saving
                                    ? org.fuin.porelo.planner.app.answers.PendingSave.StateEnum
                                            .SAVING
                                    : org.fuin.porelo.planner.app.answers.PendingSave.StateEnum
                                            .QUEUED,
                            List.copyOf(changes)));
        }
        return List.copyOf(pending);
    }

    /**
     * One line of held saves: a group alone, or groups folded as one, oldest first.
     *
     * @param groups the groups
     * @param saves each group as the board tells it alone
     */
    private record Line(List<CommandOutbox.Group> groups, List<HeldSave> saves) {

        /** The line as the board tells it: its newest save, with every save and try of it. */
        HeldSave told() {
            final HeldSave newest = saves.getLast();
            if (saves.size() == 1) {
                return newest;
            }
            final List<Map.Entry<CommandOutbox.Group, CommandOutbox.Try>> kept =
                    groups.stream()
                            .flatMap(
                                    group ->
                                            group.tries().stream()
                                                    .map(tried -> Map.entry(group, tried)))
                            .sorted(
                                    java.util.Comparator.comparing(
                                            (Map.Entry<CommandOutbox.Group, CommandOutbox.Try>
                                                            each) -> each.getValue().at()))
                            .toList();
            final List<HeldTry> tries =
                    kept.subList(Math.max(0, kept.size() - MOST_TRIES), kept.size()).stream()
                            .map(each -> tried(each.getValue(), each.getKey()))
                            .toList();
            // One folded in that may be written is never hidden by a newer one that is not.
            final HeldSave stands =
                    newest.ending() != SaveEnding.REFUSED
                            ? newest
                            : saves.stream()
                                    .filter(each -> each.ending() == SaveEnding.UNKNOWN)
                                    .reduce((older, newer) -> newer)
                                    .orElse(newest);
            return new HeldSave(
                    newest.id(),
                    saves.stream().map(HeldSave::id).toList(),
                    stands.reason(),
                    stands.ending(),
                    stands.matches(),
                    newest.changes(),
                    tries.isEmpty() ? null : tries.getLast().answer(),
                    tries,
                    newest.run(),
                    newest.earlier(),
                    newest.resendable(),
                    newest.repository(),
                    newest.branch(),
                    newest.commands());
        }
    }

    /** What folds held groups into one line. */
    private record Fold(
            String target,
            String field,
            @Nullable String saved,
            String story,
            boolean earlier,
            String repository,
            String branch) {}

    /**
     * The lines of a project's held saves, in the order of each line's oldest group.
     *
     * @param project the project's name, for the log
     * @param saves the project's held saves
     * @param board the board they are shown beside, whose values tell what each would change; null
     *     where no value now is asked for, since the lines are the groups' alone
     * @param readAt when that board was read, or empty when its store tells no time
     * @param logged whether a group left out is logged
     * @return the lines
     */
    private static List<Line> lines(
            final String project,
            final HeldSaves saves,
            final @Nullable Board board,
            final Optional<java.time.Instant> readAt,
            final boolean logged) {
        final List<List<CommandOutbox.Group>> groups = new ArrayList<>();
        final List<List<HeldSave>> told = new ArrayList<>();
        final Map<Fold, Integer> folds = new LinkedHashMap<>();
        for (final CommandOutbox.Group group : saves.groups()) {
            if (!stopped(group)) {
                // One with a command refused beside others still to be sent is a pending save.
                continue;
            }
            final Optional<HeldSave> answer = answer(project, saves, group, board, readAt, logged);
            if (answer.isEmpty()) {
                continue;
            }
            final Fold fold = fold(group);
            final Integer at = fold == null ? null : folds.get(fold);
            if (at == null || groups.get(at).size() == MOST_SAVES) {
                if (fold != null) {
                    folds.put(fold, groups.size());
                }
                groups.add(new ArrayList<>(List.of(group)));
                told.add(new ArrayList<>(List.of(answer.get())));
            } else {
                groups.get(at).add(group);
                told.get(at).add(answer.get());
            }
        }
        final List<Line> lines = new ArrayList<>();
        for (int i = 0; i < groups.size(); i++) {
            lines.add(new Line(List.copyOf(groups.get(i)), List.copyOf(told.get(i))));
        }
        return lines;
    }

    /**
     * What folds a group with others: its one command not yet written, when that command makes
     * exactly one change; null for any other group, which stays a line of its own, since a resend
     * of another group would not write all it holds.
     */
    private static @Nullable Fold fold(final CommandOutbox.Group group) {
        final List<CommandOutbox.Told> open =
                group.commands().stream()
                        .filter(told -> told.state() != CommandOutbox.State.DONE)
                        .toList();
        if (open.size() != 1) {
            return null;
        }
        final List<HeldChange> changes = HeldChanges.of(open.getFirst());
        if (changes.size() != 1) {
            return null;
        }
        final HeldChange change = changes.getFirst();
        return new Fold(
                change.target(),
                change.field(),
                change.saved(),
                group.story(),
                group.earlier(),
                group.source().repository(),
                group.source().branch());
    }

    /**
     * The groups of every line, each oldest first, from the groups alone.
     *
     * @param project the project's name, for the log
     * @param saves the project's held saves
     * @return the lines' groups
     */
    static List<List<CommandOutbox.Group>> groupLines(final String project, final HeldSaves saves) {
        return lines(project, saves, null, Optional.empty(), true).stream()
                .map(Line::groups)
                .toList();
    }

    /**
     * The ids of the line a held save is told in, oldest first, from the groups alone; the save
     * alone when no line holds it.
     */
    static List<String> line(final String project, final HeldSaves saves, final String id) {
        return lines(project, saves, null, Optional.empty(), true).stream()
                .map(line -> line.saves().stream().map(HeldSave::id).toList())
                .filter(ids -> ids.contains(id))
                .findFirst()
                .orElse(List.of(id));
    }

    /**
     * Whether a save still going is being written rather than waiting whole: a command of it is
     * under way, or a part of it is written and the rest waits.
     *
     * @param group a group with a command waiting or under way
     * @return true when it is told as being written
     */
    static boolean saving(final CommandOutbox.Group group) {
        return group.commands().stream()
                .anyMatch(
                        t ->
                                t.state() == CommandOutbox.State.IN_FLIGHT
                                        || t.state() == CommandOutbox.State.DONE
                                        || t.partly());
    }

    /** Whether the group is refused or held, with no command waiting or under way. */
    static boolean stopped(final CommandOutbox.Group group) {
        return group.commands().stream().anyMatch(t -> STOPPED.contains(t.state()))
                && group.commands().stream().noneMatch(t -> GOING.contains(t.state()));
    }

    private static Optional<HeldSave> answer(
            final String project,
            final HeldSaves saves,
            final CommandOutbox.Group group,
            final @Nullable Board board,
            final Optional<java.time.Instant> readAt,
            final boolean logged) {
        if (!SAVE.matcher(group.id()).matches()) {
            unshown(logged, project, group, "its id is no save's id");
            return Optional.empty();
        }
        if (group.commands().size() > MOST_COMMANDS) {
            unshown(
                    logged,
                    project,
                    group,
                    "it holds more commands than the held-save list carries");
            return Optional.empty();
        }
        final String repository = group.source().repository();
        final String branch = group.source().branch();
        if (group.earlier()
                && (repository.length() > MOST_REPOSITORY
                        || branch.length() > MOST_BRANCH
                        || repository.codePoints().anyMatch(Writes.Reason::unshown)
                        || branch.codePoints().anyMatch(Writes.Reason::unshown))) {
            unshown(logged, project, group, "its source cannot be told as the board describes");
            return Optional.empty();
        }
        final Stands stands = stands(saves, group, board, readAt);
        final List<HeldCommand> commands = new ArrayList<>();
        for (final CommandOutbox.Told told : group.commands()) {
            final Optional<HeldCommand> command = command(told, group, board, stands.ending());
            if (command.isEmpty()) {
                unshown(
                        logged,
                        project,
                        group,
                        "a command of it cannot be told as the board describes");
                return Optional.empty();
            }
            commands.add(command.get());
        }
        final List<HeldChange> changes = new ArrayList<>();
        for (final CommandOutbox.Told told : group.commands()) {
            if (told.state() != CommandOutbox.State.DONE) {
                // A save kept from another source writes items of another board: no value
                // of the board shown is theirs.
                changes.addAll(
                        board == null
                                ? HeldChanges.of(told)
                                : HeldChanges.of(
                                        told, board, group.earlier() ? Optional.empty() : readAt));
            }
        }
        if (changes.size() > MOST_CHANGES
                || changes.stream()
                        .anyMatch(
                                c ->
                                        !TARGET.matcher(c.target()).matches()
                                                || !FIELD.matcher(c.field()).matches())) {
            unshown(
                    logged,
                    project,
                    group,
                    "what it would change cannot be told as the board describes");
            return Optional.empty();
        }
        final List<CommandOutbox.Try> kept = group.tries();
        final List<HeldTry> tries =
                kept.subList(Math.max(0, kept.size() - MOST_TRIES), kept.size()).stream()
                        .map(each -> tried(each, group))
                        .toList();
        final @Nullable HeldAnswer answer = tries.isEmpty() ? null : tries.getLast().answer();
        final boolean run = !group.story().isEmpty();
        final boolean resendable =
                !group.earlier()
                        && !refusedForContent(group)
                        && (!run || saves.runs().resavable(group.story(), group.id()));
        return Optional.of(
                new HeldSave(
                        group.id(),
                        List.of(group.id()),
                        stands.reason(),
                        stands.ending(),
                        stands.matches().isEmpty() ? null : stands.matches(),
                        changes,
                        answer,
                        tries,
                        run,
                        group.earlier(),
                        resendable,
                        group.earlier() ? repository : null,
                        group.earlier() && !branch.isEmpty() ? branch : null,
                        commands));
    }

    /** A try as the board tells it: the outbox keeps only sound ones, so each fits the board. */
    private static HeldTry tried(final CommandOutbox.Try kept, final CommandOutbox.Group group) {
        final CommandOutbox.Answer answer = kept.answer();
        return new HeldTry(
                kept.at().toString(),
                kept.result() == CommandOutbox.State.REFUSED
                        ? HeldTry.ResultEnum.REFUSED
                        : HeldTry.ResultEnum.HELD,
                HeldReasons.of(kept.why().name(), clean(kept.why().subject()), kept.why().thrown()),
                answer.equals(CommandOutbox.Answer.NONE)
                        ? null
                        : new HeldAnswer(
                                answer.status(),
                                answer.text(),
                                answer.requestId().isEmpty() ? null : answer.requestId()),
                outcomes(kept, group));
    }

    /** How each command of one try over several ended; null for a try of one. */
    private static @Nullable List<HeldOutcome> outcomes(
            final CommandOutbox.Try kept, final CommandOutbox.Group group) {
        final List<HeldOutcome> outcomes = new ArrayList<>();
        for (final CommandOutbox.Told told : group.commands()) {
            final CommandOutbox.@Nullable State state = kept.outcomes().get(told.id());
            if (state != null) {
                outcomes.add(
                        new HeldOutcome(
                                told.id(),
                                makes(told.kind()) ? named(told.target()) : told.target(),
                                switch (state) {
                                    case DONE -> SaveEnding.SAVED;
                                    case REFUSED -> SaveEnding.REFUSED;
                                    case HELD ->
                                            kept.untold() ? SaveEnding.UNKNOWN : SaveEnding.HELD;
                                    case QUEUED, IN_FLIGHT -> SaveEnding.NOT_SENT;
                                }));
            }
        }
        return outcomes.isEmpty() ? null : List.copyOf(outcomes);
    }

    /**
     * How a refused or held group stands, in the words told everywhere.
     *
     * @param ending its ending
     * @param reason why, in one sentence
     * @param matches the items like what it makes; empty where none is known
     */
    record Stands(SaveEnding ending, String reason, List<String> matches) {}

    /**
     * Tells how a refused or held group stands, asking the tracker nothing.
     *
     * @param saves the project's held saves
     * @param group the group
     * @param board the board shown beside it, or null where none is
     * @param readAt when that board was read, or empty when its store tells no time
     * @return how it stands
     */
    static Stands stands(
            final HeldSaves saves,
            final CommandOutbox.Group group,
            final @Nullable Board board,
            final Optional<java.time.Instant> readAt) {
        final CommandOutbox.Told stopped =
                group.commands().stream()
                        .filter(t -> STOPPED.contains(t.state()))
                        .findFirst()
                        .orElseThrow();
        final @Nullable SaveFailure why = stopped.why();
        final UnknownOutcomes.Ended ended =
                UnknownOutcomes.ended(
                        group,
                        board,
                        readAt,
                        saves.clock(),
                        saves.untoldWait(),
                        tried -> saves.looked(group, tried));
        return new Stands(
                ended.ending(),
                ended.words()
                        .orElseGet(
                                () ->
                                        why == null
                                                ? HeldReasons.of("", "")
                                                : HeldReasons.of(
                                                        why.name(),
                                                        clean(why.subject()),
                                                        stopped.thrown())),
                ended.matches().stream()
                        .map(HeldSaveLines::clean)
                        .filter(each -> !each.isEmpty())
                        .distinct()
                        .limit(CommandOutbox.MOST_MATCHES)
                        .toList());
    }

    /**
     * Whether a command of the outbox's kind makes a new item under a title.
     *
     * @param kind the outbox's kind of a command
     * @return true for a new issue, idea or story
     */
    static boolean makes(final String kind) {
        final HeldCommand.KindEnum known = KINDS.get(kind);
        return known != null && CREATES.contains(known);
    }

    private static Optional<HeldCommand> command(
            final CommandOutbox.Told told,
            final CommandOutbox.Group group,
            final @Nullable Board board,
            final SaveEnding save) {
        final HeldCommand.KindEnum kind = KINDS.get(told.kind());
        if (kind == null) {
            return Optional.empty();
        }
        final String target = CREATES.contains(kind) ? named(told.target()) : told.target();
        if (!COMMAND.matcher(told.id()).matches() || !TARGET.matcher(target).matches()) {
            return Optional.empty();
        }
        if (told.state() == CommandOutbox.State.IN_FLIGHT) {
            // A command under way is never told as one at rest.
            return Optional.empty();
        }
        final HeldCommand.StateEnum state = HeldCommand.StateEnum.fromValue(told.state().name());
        final @Nullable SaveFailure why = told.why();
        final HeldCommand.ReasonEnum reason;
        try {
            reason =
                    why == null
                            ? HeldCommand.ReasonEnum.NONE
                            : HeldCommand.ReasonEnum.fromValue(why.name());
        } catch (final IllegalArgumentException unknown) {
            return Optional.empty();
        }
        final String subject = why == null ? "" : why.subject();
        return Optional.of(
                new HeldCommand(
                        told.id(),
                        kind,
                        target,
                        state,
                        reason,
                        UnknownOutcomes.ending(told, group, save),
                        told.thrown().isEmpty() ? null : told.thrown(),
                        clean(subject),
                        CREATES.contains(kind) && told.state() != CommandOutbox.State.DONE
                                ? creates(told, group, board)
                                : null));
    }

    /** The most issues a held idea names as made with its story. */
    private static final int MOST_ISSUES = 200;

    /**
     * What a command that makes a new item makes, as the person reads it: its title, the titles of
     * the issues made with an idea's story, whether the tracker told how the save's last try ended,
     * and the one item that already stands under its title while it did not. Null when a title is
     * empty or not clean, so the command is told without it.
     *
     * @param told the command, one of the kinds {@link #CREATES} names
     * @param group its group
     * @param board the board shown beside it, or null where none is
     * @return what it makes, or null
     */
    private static @Nullable HeldCreate creates(
            final CommandOutbox.Told told,
            final CommandOutbox.Group group,
            final @Nullable Board board) {
        final CommandOutbox.Changes changes = told.changes();
        final @Nullable String title;
        final @Nullable List<String> issues;
        switch (told.kind()) {
            case "createIssue" -> {
                if (changes.issues().size() != 1) {
                    return null;
                }
                title = changes.issues().getFirst().title();
                issues = null;
            }
            case "createIdea" -> {
                title = changes.values().get("title");
                issues = changes.issues().stream().map(CommandOutbox.IssueData::title).toList();
            }
            case "createStory" -> {
                title = changes.values().get("title");
                issues = null;
            }
            default -> {
                return null;
            }
        }
        if (title == null
                || !shown(title)
                || issues != null
                        && (issues.size() > MOST_ISSUES
                                || !issues.stream().allMatch(HeldSaveLines::shown))) {
            return null;
        }
        final boolean known = !UnknownOutcomes.mayStand(group, told);
        return new HeldCreate(
                title,
                issues,
                known,
                known || board == null ? null : UnknownOutcomes.standing(told, board).orElse(null));
    }

    /** Whether a title is told as it is: not empty, bounded and shown. */
    private static boolean shown(final String title) {
        return !title.isEmpty() && clean(title).equals(title);
    }

    /**
     * A repository by its name, the last part of a clone URL without {@code .git}: the outbox keeps
     * a new item's repository as its source names it, the board by the name alone.
     */
    private static String named(final String repository) {
        final String last =
                repository.substring(
                        Math.max(repository.lastIndexOf('/'), repository.lastIndexOf(':')) + 1);
        return last.endsWith(".git") ? last.substring(0, last.length() - ".git".length()) : last;
    }

    /** The subject when its words are bounded and shown; empty otherwise. */
    static String clean(final String subject) {
        return subject.length() > MOST_SUBJECT
                        || subject.codePoints().anyMatch(Writes.Reason::unshown)
                ? ""
                : subject;
    }

    /** The untold groups warned of in this run, by project, group and reason. */
    private static final Set<String> WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** How many untold groups are remembered before the memory starts anew. */
    private static final int MOST_WARNED = 1000;

    private static void unshown(
            final boolean logged,
            final String project,
            final CommandOutbox.Group group,
            final String why) {
        if (!logged) {
            return;
        }
        // Every board frame answers the list again: a group is told once per run, not per frame.
        if (WARNED.size() >= MOST_WARNED) {
            WARNED.clear();
        }
        if (!WARNED.add(project + "\n" + group.id() + "\n" + why)) {
            return;
        }
        LOG.warn(
                "A held save of project {} is left out of its held-save list: {} ({})",
                LogText.of(project),
                why,
                SAVE.matcher(group.id()).matches() ? group.id() : "no save's id");
    }

    /**
     * Whether the store refused the group for the words it would write, so that sending the same
     * words again can never pass: a text refused as not savable. A refusal judged on the board, a
     * run's among them, can pass once the board changes, and stays resendable.
     *
     * @param group a held group
     * @return true when its first stopped command is a text refused as not savable
     */
    static boolean refusedForContent(final CommandOutbox.Group group) {
        return group.commands().stream()
                .filter(t -> STOPPED.contains(t.state()))
                .findFirst()
                .filter(t -> "text".equals(t.kind()))
                .map(CommandOutbox.Told::why)
                .filter(why -> "NotSavable".equals(why.name()))
                .isPresent();
    }
}
