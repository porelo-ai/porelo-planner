package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.planner.app.answers.HeldStanding;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandShown;
import org.fuin.porelo.planner.store.Ids;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Version;
import org.jspecify.annotations.Nullable;

/**
 * A held window save whose write the tracker did not tell, judged on a board read late enough after
 * its try to show what that try wrote: written, so it settles; not written, so it is sent again
 * once; or neither surely, so it stays held for the person with words that say why. A create is
 * looked for by its target repository, its title and a making at or after its try began, over the
 * board's items and the open issues of its repositories outside the project. It reads only the
 * board it is given, and writes nothing.
 */
final class UnknownOutcomes {

    /**
     * How long after a try whose outcome the tracker did not tell a board read begins before it is
     * trusted to show that try's write: the tracker's lag between a write and a read of it.
     */
    static final Duration LAG = Duration.ofMinutes(5);

    /** The kinds that set a value, so a resend of one already written changes nothing. */
    private static final Set<String> SETS =
            Set.of("write", "fields", "text", "blockers", "storyIssues", "labels");

    /** What the board says of a held save whose write the tracker did not tell. */
    enum Verdict {
        /** Written: the board holds all of it, every create found exactly once. */
        WRITTEN,
        /** Not written: nothing of it the board holds would be written twice by a resend. */
        NOT_WRITTEN,
        /** Neither surely: it stays held for the person, for the cause its judgment names. */
        HELD
    }

    /** Why a save the board cannot settle stays held, each with its own words. */
    enum Cause {
        /** Settled by the board: written or not written. */
        NONE("", ""),
        /** An item it makes was found more than once since its try began. */
        TWICE(
                "The save may have been written twice; check the tracker before you resend or drop"
                        + " it.",
                "The save may have been written twice to %s; check it there before you resend or"
                        + " drop it."),
        /** No look covers where it writes: a comment, another store, or a board read cut short. */
        UNCOVERED(
                "The planner cannot see on its board whether the save was written; check the"
                        + " tracker before you resend or drop it.",
                "The planner cannot see on its board whether the save to %s was written; check it"
                        + " there before you resend or drop it."),
        /** When its try began is not known, so nothing found can be told as its own. */
        UNBEGUN(
                "When the save was sent is not known, so the planner cannot tell what it made;"
                        + " check the tracker before you resend or drop it.",
                "When the save to %s was sent is not known, so the planner cannot tell what it"
                        + " made; check it there before you resend or drop it."),
        /** An item of its title was found whose making the tracker did not date. */
        UNDATED(
                "The tracker did not say when the items of the save's title were made, so the"
                        + " planner cannot tell whether the save made them; check the tracker.",
                "The tracker did not say when the items of the save's title in %s were made, so the"
                        + " planner cannot tell whether the save made them; check it there."),
        /** Only items of its title made before its try began were found. */
        OLDER(
                "An item of the save's title was made before the save was sent, and none since;"
                        + " check the tracker whether the save made it before you resend or drop"
                        + " it.",
                "An item of the save's title in %s was made before the save was sent, and none"
                        + " since; check there whether the save made it before you resend or drop"
                        + " it."),
        /** What it made stands, and another part of it does not. */
        PARTLY(
                "Part of the save stands on the tracker and part does not; check it there before"
                        + " you resend or drop it.",
                "Part of the save to %s stands on the tracker and part does not; check it there"
                        + " before you resend or drop it."),
        /** An item it was judged on changed since. */
        CHANGED(
                "An item of the save changed since the save was judged; check the tracker before"
                        + " you resend or drop it.",
                "An item of the save to %s changed since the save was judged; check it there"
                        + " before you resend or drop it."),
        /** The board cannot tell it for another reason, such as a reason written as a comment. */
        UNSURE(
                "The planner cannot tell from its board whether the save was written; check the"
                        + " tracker before you resend or drop it.",
                "The planner cannot tell from its board whether the save to %s was written; check"
                        + " it there before you resend or drop it."),
        /**
         * It makes a new item, and its one try ended untold while no board has judged it yet, so a
         * resend may make that item twice.
         */
        UNTOLD(
                "The tracker did not say whether the new item was made; sending it again may make a"
                        + " second one.",
                "The tracker did not say whether %s got the new item; sending it again may make a"
                        + " second one."),
        /** A second try of it ended untold as well, so it is never sent again on its own. */
        AGAIN(
                "The tracker did not say twice whether the save was written; check it there.",
                "The tracker did not say twice whether the save to %s was written; check it"
                        + " there.");

        private final String plain;

        private final String named;

        Cause(final String plain, final String named) {
            this.plain = plain;
            this.named = named;
        }

        /** The words for the person, naming what the save writes to unless that is empty. */
        String words(final String subject) {
            return subject.isEmpty() ? plain : named.formatted(subject);
        }
    }

    /**
     * A judgment of a held save.
     *
     * @param verdict what the board says
     * @param items the items it wrote or made, for one written; empty otherwise
     * @param cause why it stays held, {@link Cause#NONE} for one the board settles
     */
    record Judgment(Verdict verdict, List<String> items, Cause cause) {

        /** Copies the items. */
        Judgment {
            items = List.copyOf(items);
        }

        static Judgment held(final Cause cause) {
            return new Judgment(Verdict.HELD, List.of(), cause);
        }
    }

    /** What a look for one command found. */
    private enum Found {
        ONE,
        NONE,
        MANY,
        UNCOVERED,
        UNBEGUN,
        UNDATED,
        OLDER,
        PARTLY,
        UNSURE
    }

    private record Look(Found found, List<String> items) {

        static Look of(final Found found) {
            return new Look(found, List.of());
        }
    }

    /** The order in which the looks of several commands name the cause of a hold. */
    private static final List<Found> WORST =
            List.of(
                    Found.MANY,
                    Found.UNCOVERED,
                    Found.UNBEGUN,
                    Found.UNDATED,
                    Found.OLDER,
                    Found.UNSURE,
                    Found.PARTLY);

    private UnknownOutcomes() {}

    /**
     * How many tries of a group ended held with an outcome the tracker did not tell.
     *
     * @param group the group
     * @return their number
     */
    static long untoldTries(final CommandOutbox.Group group) {
        return group.tries().stream().filter(UnknownOutcomes::untold).count();
    }

    /**
     * Whether a try ended held because the tracker did not tell its outcome; a part the tracker
     * told written is no such try.
     */
    static boolean untold(final CommandOutbox.Try tried) {
        return tried.result() == CommandOutbox.State.HELD && tried.untold();
    }

    /**
     * Whether a command of a group makes a new item the tracker may already hold: the command makes
     * one, the group is a window's of this source, the command is the first the group holds or
     * refused, the one its newest try stopped at, and that try ended without the tracker telling
     * whether it wrote. A command held behind it was never sent, so its outcome is known.
     *
     * @param group the group
     * @param told one of its commands
     * @return true when the command's item may stand
     */
    static boolean mayStand(final CommandOutbox.Group group, final CommandOutbox.Told told) {
        return HeldSaveLines.makes(told.kind())
                && told.state() == CommandOutbox.State.HELD
                && group.commands().stream()
                        .filter(
                                each ->
                                        each.state() == CommandOutbox.State.HELD
                                                || each.state() == CommandOutbox.State.REFUSED)
                        .findFirst()
                        .filter(first -> first.id().equals(told.id()))
                        .isPresent()
                && group.story().isEmpty()
                && !group.earlier()
                && newest(group).filter(UnknownOutcomes::untold).isPresent();
    }

    private static Optional<CommandOutbox.Try> newest(final CommandOutbox.Group group) {
        return group.tries().stream().max(java.util.Comparator.comparing(CommandOutbox.Try::at));
    }

    /**
     * The one untold try of a group the planner may judge by itself: a window's group of this
     * source, held with nothing under way, whose newest try ended untold and which no try ended so
     * before, so it is sent again on its own at most once.
     *
     * @param group the group
     * @return its untold try; empty for any other group
     */
    static Optional<CommandOutbox.Try> judgeable(final CommandOutbox.Group group) {
        if (!group.story().isEmpty() || group.earlier() || !HeldSaveLines.stopped(group)) {
            return Optional.empty();
        }
        final Optional<CommandOutbox.Try> newest = newest(group);
        if (newest.isEmpty() || !untold(newest.get()) || untoldTries(group) != 1) {
            return Optional.empty();
        }
        return newest;
    }

    /**
     * Whether a board read at the time given is trusted to show what a try that ended then wrote:
     * read, and now, at least {@link #LAG} after it.
     *
     * @param tried when the try ended
     * @param readAt when the board's read began
     * @param clock the clock now is read from
     * @return true once both lie past the lag
     */
    static boolean trusted(final Instant tried, final Instant readAt, final Clock clock) {
        final Instant after = tried.plus(LAG);
        return !readAt.isBefore(after) && !clock.instant().isBefore(after);
    }

    /**
     * Judges a held group by its one untold try, on a board trusted to show it. Whether the items
     * it was judged on still stand as judged is read last, only of those items and only once
     * nothing else holds it.
     *
     * @param group the group
     * @param board the board
     * @param readAt when the board's read began
     * @param tried its untold try
     * @return the judgment
     */
    static Judgment judge(
            final CommandOutbox.Group group,
            final Board board,
            final Instant readAt,
            final CommandOutbox.Try tried) {
        final List<CommandOutbox.Told> open =
                group.commands().stream()
                        .filter(told -> told.state() != CommandOutbox.State.DONE)
                        .toList();
        if (open.isEmpty()) {
            return Judgment.held(Cause.UNSURE);
        }
        final @Nullable Instant since = tried.begins() ? tried.begun() : null;
        final List<String> items = new ArrayList<>();
        final List<Found> held = new ArrayList<>();
        boolean createFound = false;
        boolean notWritten = false;
        for (final CommandOutbox.Told told : open) {
            final boolean create = !SETS.contains(told.kind());
            final Look look = create ? created(told, board, since) : set(told, board, readAt);
            switch (look.found()) {
                case ONE -> {
                    items.addAll(look.items());
                    createFound |= create;
                }
                case NONE -> notWritten = true;
                default -> held.add(look.found());
            }
        }
        for (final Found worst : WORST) {
            if (held.contains(worst)) {
                return Judgment.held(cause(worst));
            }
        }
        if (createFound && notWritten) {
            // A resend would make again what one of them made.
            return Judgment.held(Cause.PARTLY);
        }
        if (!notWritten) {
            return new Judgment(
                    Verdict.WRITTEN, List.copyOf(new java.util.LinkedHashSet<>(items)), Cause.NONE);
        }
        if (!unchanged(open, board)) {
            // An item it was judged on moved since, by part of its own write or by someone else:
            // sent again, it would be written over that change unseen.
            return Judgment.held(Cause.CHANGED);
        }
        return new Judgment(Verdict.NOT_WRITTEN, List.of(), Cause.NONE);
    }

    private static Cause cause(final Found found) {
        return switch (found) {
            case MANY -> Cause.TWICE;
            case UNCOVERED -> Cause.UNCOVERED;
            case UNBEGUN -> Cause.UNBEGUN;
            case UNDATED -> Cause.UNDATED;
            case OLDER -> Cause.OLDER;
            case PARTLY -> Cause.PARTLY;
            default -> Cause.UNSURE;
        };
    }

    /**
     * Whether every item the commands were judged on stands on the board at the whole version it
     * was judged on, as a command begun before a stop must to wait again. A store checks a write
     * only at the parts it writes and reads, so a change elsewhere on the item, such as a link a
     * part of the untold write made, would not refuse a resend; this rule does. Only the items
     * judged are looked up, never the versions of the whole board.
     */
    private static boolean unchanged(final List<CommandOutbox.Told> open, final Board board) {
        final Map<String, String> judged = new java.util.HashMap<>();
        open.forEach(told -> judged.putAll(told.judged()));
        if (judged.isEmpty()) {
            return true;
        }
        final Map<String, List<String>> held = new java.util.HashMap<>();
        final java.util.function.BiConsumer<String, Version> seen =
                (id, version) -> {
                    if (judged.containsKey(id)) {
                        held.computeIfAbsent(id, key -> new ArrayList<>()).add(version.value());
                    }
                };
        board.issues().forEach(item -> seen.accept(item.id(), item.version()));
        board.stories().forEach(item -> seen.accept(item.id(), item.version()));
        board.unlisted().forEach(item -> seen.accept(item.id(), item.version()));
        for (final Map.Entry<String, String> each : judged.entrySet()) {
            final List<String> now = held.getOrDefault(each.getKey(), List.of());
            if (now.size() != 1 || !now.getFirst().equals(each.getValue())) {
                return false;
            }
        }
        return true;
    }

    /**
     * The words for a held save the planner leaves to the person after judging it: one whose write
     * the tracker did not tell twice, or one a board read past the tracker's lag cannot settle,
     * each with its own cause; empty for any other, which keeps the words of its reason.
     *
     * @param group the group
     * @param board the board shown beside it, or null where none is
     * @param readAt when that board's read began, or empty when its store tells no time
     * @param clock the clock the tracker's lag is measured by
     * @return the sentence
     */
    static Optional<String> words(
            final CommandOutbox.Group group,
            final @Nullable Board board,
            final Optional<Instant> readAt,
            final Clock clock) {
        if (!group.story().isEmpty() || group.earlier()) {
            return Optional.empty();
        }
        final Optional<CommandOutbox.Try> newest = newest(group);
        if (newest.isEmpty() || !untold(newest.get())) {
            return Optional.empty();
        }
        final String subject = subject(group, board);
        if (untoldTries(group) > 1) {
            return Optional.of(Cause.AGAIN.words(subject));
        }
        if (board != null
                && readAt.isPresent()
                && HeldSaveLines.stopped(group)
                && trusted(newest.get().at(), readAt.get(), clock)) {
            final Judgment judged = judge(group, board, readAt.get(), newest.get());
            // A board that settles it, written or not, leaves the save its own reason until the
            // settling or the resend takes it out of the list.
            return judged.verdict() == Verdict.HELD
                    ? Optional.of(judged.cause().words(subject))
                    : Optional.empty();
        }
        // Not judged yet: a create sent again now may make its item twice.
        return group.commands().stream().anyMatch(told -> mayStand(group, told))
                ? Optional.of(Cause.UNTOLD.words(subject))
                : Optional.empty();
    }

    /**
     * The one item that stands under the title a command makes, in the repository it makes it in:
     * an issue for a new issue, a story for a new story or idea, or an open issue of the project's
     * repositories outside it, whenever it was made. Empty when the board does not cover that
     * repository, or holds none or more than one.
     *
     * @param told a command that makes a new item
     * @param board the board shown beside it
     * @return the item
     */
    static Optional<HeldStanding> standing(final CommandOutbox.Told told, final Board board) {
        final CommandOutbox.Changes changes = told.changes();
        final List<HeldStanding> found = new ArrayList<>();
        final String repository;
        final @Nullable String title;
        switch (told.kind()) {
            case "createIssue" -> {
                if (changes.issues().size() != 1) {
                    return Optional.empty();
                }
                final CommandOutbox.IssueData data = changes.issues().getFirst();
                repository = data.repository().isEmpty() ? own(board) : data.repository();
                title = data.title();
                for (final Issue issue : board.issues()) {
                    if (issue.repository().equals(repository) && issue.title().equals(title)) {
                        found.add(standing(issue.id(), issue.title(), issue.link()));
                    }
                }
            }
            case "createIdea", "createStory" -> {
                repository = own(board);
                title = changes.values().get("title");
                for (final Story story : board.stories()) {
                    final String in =
                            Ids.isReference(story.id()) ? Ids.repositoryOf(story.id()) : repository;
                    if (in.equals(repository) && story.title().equals(title)) {
                        found.add(standing(story.id(), story.title(), story.link()));
                    }
                }
            }
            default -> {
                return Optional.empty();
            }
        }
        if (title == null || !covers(board, repository)) {
            return Optional.empty();
        }
        for (final UnlistedIssue issue : board.unlisted()) {
            if (issue.repository().equals(repository) && issue.title().equals(title)) {
                found.add(standing(issue.id(), issue.title(), issue.link()));
            }
        }
        return found.size() == 1 && found.getFirst().id().length() <= MOST_ID
                ? Optional.of(found.getFirst())
                : Optional.empty();
    }

    /** The most UTF-16 units the id of an item standing under a create's title holds. */
    private static final int MOST_ID = 256;

    private static HeldStanding standing(
            final String id, final String title, final java.net.@Nullable URI link) {
        return new HeldStanding(id, title, link);
    }

    /** What the first command not written writes to, as the person reads it; empty if unshown. */
    private static String subject(final CommandOutbox.Group group, final @Nullable Board board) {
        final Optional<CommandOutbox.Told> first =
                group.commands().stream()
                        .filter(told -> told.state() != CommandOutbox.State.DONE)
                        .findFirst();
        if (first.isEmpty()) {
            return "";
        }
        final CommandOutbox.Told told = first.get();
        final String target =
                switch (told.kind()) {
                    case "createIssue" ->
                            told.changes().issues().isEmpty()
                                    ? ""
                                    : told.changes().issues().getFirst().repository();
                    case "createIdea", "createStory" -> board == null ? "" : own(board);
                    default -> told.target();
                };
        return HeldSaveLines.clean(target);
    }

    /** A command that sets values: written when the board holds every one of them. */
    private static Look set(
            final CommandOutbox.Told told, final Board board, final Instant readAt) {
        if (!told.changes().issueReasons().isEmpty() || !told.changes().storyReasons().isEmpty()) {
            // A reason is written as a comment: sent again, it would stand twice.
            return Look.of(Found.UNSURE);
        }
        if (HeldChanges.settled(told, board, Optional.of(readAt))
                || CommandShown.shows(OutboxStates.command(entry(told)), board)) {
            return new Look(Found.ONE, List.of(told.target()));
        }
        return Look.of(Found.NONE);
    }

    /** The command as an entry of the outbox, to read the command it keeps. */
    private static CommandOutbox.Entry entry(final CommandOutbox.Told told) {
        return new CommandOutbox.Entry(
                "",
                told.id(),
                told.kind(),
                told.target(),
                told.judged(),
                told.changes(),
                told.state(),
                CommandOutbox.Why.NONE,
                false,
                "",
                "",
                List.of());
    }

    /**
     * A command that makes something: found when its look finds it exactly once, made at or after
     * its try began.
     *
     * @param since when its try began, or null when that is not known
     */
    private static Look created(
            final CommandOutbox.Told told, final Board board, final @Nullable Instant since) {
        final CommandOutbox.Changes changes = told.changes();
        return switch (told.kind()) {
            case "createIssue" ->
                    changes.issues().size() != 1
                            ? Look.of(Found.UNSURE)
                            : issue(board, changes.issues().getFirst(), since);
            case "createStory" -> story(board, changes.values().get("title"), since);
            case "createIdea" -> {
                final List<Look> looks = new ArrayList<>();
                looks.add(story(board, changes.values().get("title"), since));
                changes.issues().forEach(data -> looks.add(issue(board, data, since)));
                yield all(looks);
            }
            case "addUnlisted" -> added(board, told.target());
            // A board holds no comment, so no look covers one.
            case "comment" -> Look.of(Found.UNCOVERED);
            default -> Look.of(Found.UNSURE);
        };
    }

    /** The looks of the items one command makes, as one. */
    private static Look all(final List<Look> looks) {
        for (final Found worst : WORST) {
            if (looks.stream().anyMatch(look -> look.found() == worst)) {
                return Look.of(worst);
            }
        }
        if (looks.stream().allMatch(look -> look.found() == Found.ONE)) {
            return new Look(
                    Found.ONE, looks.stream().flatMap(look -> look.items().stream()).toList());
        }
        if (looks.stream().allMatch(look -> look.found() == Found.NONE)) {
            return Look.of(Found.NONE);
        }
        // Made in part: sent again, the part made would stand twice.
        return Look.of(Found.PARTLY);
    }

    /** An issue outside the project added to it: found once it is an item of the board. */
    private static Look added(final Board board, final String id) {
        if (board.issue(id).isPresent() || board.story(id).isPresent()) {
            return new Look(Found.ONE, List.of(id));
        }
        if (board.unlisted().stream().anyMatch(issue -> issue.id().equals(id))) {
            return Look.of(Found.NONE);
        }
        return Look.of(Found.UNSURE);
    }

    private static Look issue(
            final Board board, final CommandOutbox.IssueData data, final @Nullable Instant since) {
        final String repository = data.repository().isEmpty() ? own(board) : data.repository();
        if (!covers(board, repository)) {
            return Look.of(Found.UNCOVERED);
        }
        final List<Made> made = new ArrayList<>();
        for (final Issue issue : board.issues()) {
            if (issue.repository().equals(repository) && issue.title().equals(data.title())) {
                made.add(new Made(issue.id(), issue.created()));
            }
        }
        unlisted(board, repository, data.title(), made);
        return found(made, since);
    }

    private static Look story(
            final Board board, final @Nullable String title, final @Nullable Instant since) {
        final String repository = own(board);
        if (title == null) {
            return Look.of(Found.UNSURE);
        }
        if (!covers(board, repository)) {
            return Look.of(Found.UNCOVERED);
        }
        final List<Made> made = new ArrayList<>();
        for (final Story story : board.stories()) {
            final String in =
                    Ids.isReference(story.id()) ? Ids.repositoryOf(story.id()) : repository;
            if (in.equals(repository) && story.title().equals(title)) {
                made.add(new Made(story.id(), story.created()));
            }
        }
        unlisted(board, repository, title, made);
        return found(made, since);
    }

    private static void unlisted(
            final Board board, final String repository, final String title, final List<Made> made) {
        for (final UnlistedIssue issue : board.unlisted()) {
            if (issue.repository().equals(repository) && issue.title().equals(title)) {
                made.add(new Made(issue.id(), issue.created()));
            }
        }
    }

    /** An item of the title looked for, with when it was made, if told. */
    private record Made(String id, @Nullable Instant created) {}

    /**
     * The items of the title made at or after the try began. A begin or a making not told means the
     * look cannot judge. An item of the title the tracker dates before the try's begin cannot be
     * told from the try's own either, since the tracker's clock and the planner's need not agree:
     * none made since then leaves the create held rather than sent again.
     */
    private static Look found(final List<Made> made, final @Nullable Instant since) {
        if (since == null) {
            return Look.of(Found.UNBEGUN);
        }
        final List<String> after = new ArrayList<>();
        boolean before = false;
        for (final Made each : made) {
            final @Nullable Instant created = each.created();
            if (created == null) {
                return Look.of(Found.UNDATED);
            }
            if (created.isBefore(since)) {
                before = true;
            } else {
                after.add(each.id());
            }
        }
        return switch (after.size()) {
            case 0 -> Look.of(before ? Found.OLDER : Found.NONE);
            case 1 -> new Look(Found.ONE, after);
            default -> Look.of(Found.MANY);
        };
    }

    /**
     * Whether the board holds every open issue of a repository: one a tracker keeps, the repository
     * one of the project's, and the open issues outside the project all read.
     */
    private static boolean covers(final Board board, final String repository) {
        return board.owner() != null
                && board.repositories().stream()
                        .map(ProjectRepository::name)
                        .anyMatch(repository::equals)
                && board.faults().stream()
                        .noneMatch(fault -> fault.startsWith(Board.UNLISTED_CUT_SHORT));
    }

    /** The project's own repository, which holds its stories; empty for a board of none. */
    private static String own(final Board board) {
        return board.repositories().isEmpty() ? "" : board.repositories().getFirst().name();
    }
}
