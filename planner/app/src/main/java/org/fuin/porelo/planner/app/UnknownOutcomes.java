package org.fuin.porelo.planner.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.fuin.porelo.contracts.planner.HeldStanding;
import org.fuin.porelo.contracts.planner.SaveEnding;
import org.fuin.porelo.planner.store.AttachmentEdit;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandShown;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.ProjectRepository;
import org.fuin.porelo.planner.store.Rebasing;
import org.fuin.porelo.planner.store.Sought;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.fuin.porelo.planner.store.UnlistedIssue;
import org.fuin.porelo.planner.store.Version;
import org.jspecify.annotations.Nullable;

/**
 * A held window save whose write the tracker did not tell, judged on a board read late enough after
 * its try to show what that try wrote: written, so it settles; not written, so what is missing is
 * sent again once; or neither surely, so it stays held for the person with words that say why. A
 * create is looked for by its target repository, its title and a making at or after its try began,
 * over the board's items and the open issues of its repositories outside the project, and by its
 * exact text where the store looked for it. It reads only the board and the looks it is given, and
 * writes nothing.
 */
final class UnknownOutcomes {

    /**
     * How long the tracker may take to show a write to a read, which is also how far its clock and
     * the planner's are trusted to agree.
     */
    static final Duration LAG = Duration.ofSeconds(210);

    /**
     * How long after a try whose outcome the tracker did not tell a board read begins before it is
     * trusted to show that try's write, with the limits as they are by default: a call may go on at
     * the adapter until its own limit though its answer was lost, and the tracker lags after it.
     */
    static final Duration WAIT = wait(TrackerLimits.WRITE_WITHIN);

    /**
     * How long after an untold try a board read is trusted to show its write.
     *
     * @param within how long one call that writes may take, as set
     * @return that time and the tracker's lag
     */
    static Duration wait(final Duration within) {
        return within.plus(LAG);
    }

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
                "The new item may have been made; the tracker did not say, and the planner is"
                        + " reading the board again to tell. Sending it again now may make a second"
                        + " one.",
                "The new item may have been made in %s; the tracker did not say, and the planner is"
                        + " reading the board again to tell. Sending it again now may make a second"
                        + " one."),
        /** It changes what stands, its one try ended untold, and no board has judged it yet. */
        LOOKING(
                "The save may have been written; the tracker did not say, and the planner is"
                        + " reading the board again to tell.",
                "The save to %s may have been written; the tracker did not say, and the planner is"
                        + " reading the board again to tell."),
        /** The board told it, and the planner keeps it written or sends what is missing. */
        SETTLING(
                "The save may have been written in part; the planner read the board again and"
                        + " settles the save by itself.",
                "The save to %s may have been written in part; the planner read the board again"
                        + " and settles the save by itself."),
        /** The tracker's side looked it up to the end and cannot tell either. */
        LOOKED(
                "The tracker was searched for the save and it is still not sure whether it was"
                        + " written; check it there before you resend or drop it.",
                "The tracker was searched for the save to %s and it is still not sure whether it"
                        + " was written; check it there before you resend or drop it."),
        /** Something like what it makes stands, and the tracker cannot tell whose it is. */
        ALIKE(
                "Something that reads like the save stands on the tracker, and the tracker does"
                        + " not say whether the save made it; check it there before you resend or"
                        + " drop it.",
                "Something that reads like the save to %s stands on the tracker, and the tracker"
                        + " does not say whether the save made it; check it there before you resend"
                        + " or drop it."),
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
     * @param found for one to be sent again, its commands that stand already, by their ids, which
     *     are not sent
     * @param versions for one to be sent again, the versions its own write left of the items the
     *     rest is judged on, so that write is no change to refuse the rest for
     * @param matches the items like what the save makes: those the tracker named, for {@link
     *     Cause#ALIKE}, or those the board holds, for {@link Cause#TWICE}
     */
    record Judgment(
            Verdict verdict,
            List<String> items,
            Cause cause,
            List<String> found,
            Map<String, Version> versions,
            List<String> matches) {

        /** Copies the collections. */
        Judgment {
            items = List.copyOf(items);
            found = List.copyOf(found);
            versions = Map.copyOf(versions);
            matches = List.copyOf(matches);
        }

        static Judgment held(final Cause cause) {
            return held(cause, List.of());
        }

        static Judgment held(final Cause cause, final List<String> matches) {
            return new Judgment(Verdict.HELD, List.of(), cause, List.of(), Map.of(), matches);
        }

        /** The words for the person, with the first of what the tracker named. */
        String words(final String subject) {
            final List<String> named =
                    (cause == Cause.ALIKE ? matches : List.<String>of())
                            .stream()
                                    .map(HeldSaveLines::clean)
                                    .filter(each -> !each.isEmpty())
                                    .limit(MOST_NAMED)
                                    .toList();
            return cause.words(subject)
                    + (named.isEmpty() ? "" : " It names " + String.join(", ", named) + ".");
        }
    }

    /** How many of the items like the save its words name. */
    private static final int MOST_NAMED = 3;

    /** What a look for one command found. */
    private enum Found {
        ONE,
        NONE,
        /** It stands in part, and sent again only the rest of it is written. */
        UNFINISHED,
        MANY,
        UNCOVERED,
        UNBEGUN,
        UNDATED,
        OLDER,
        PARTLY,
        ALIKE,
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
                    Found.ALIKE,
                    Found.UNSURE,
                    Found.PARTLY);

    private UnknownOutcomes() {}

    /**
     * How often a group was sent with an outcome the tracker did not tell. Several commands of one
     * call that ended so ended in one try.
     *
     * @param group the group
     * @return the number of such calls
     */
    static long untoldTries(final CommandOutbox.Group group) {
        return group.tries().stream()
                .filter(UnknownOutcomes::untold)
                .map(CommandOutbox.Try::at)
                .distinct()
                .count();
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
                && !group.settles()
                && !group.earlier()
                && newest(group).filter(UnknownOutcomes::untold).isPresent();
    }

    /**
     * The newest try of a group; where several of its commands ended in one call, the untold ones
     * among them as one: begun when the first untold try of the group began, looked up only when
     * each of them was, with everything the tracker named for any.
     */
    private static Optional<CommandOutbox.Try> newest(final CommandOutbox.Group group) {
        final Optional<CommandOutbox.Try> last =
                group.tries().stream()
                        .max(
                                java.util.Comparator.comparing(CommandOutbox.Try::at)
                                        .thenComparing(UnknownOutcomes::untold));
        if (last.isEmpty() || !untold(last.get())) {
            return last;
        }
        final CommandOutbox.Try one = last.get();
        final List<CommandOutbox.Try> untold =
                group.tries().stream().filter(UnknownOutcomes::untold).toList();
        final List<CommandOutbox.Try> call =
                untold.stream().filter(each -> each.at().equals(one.at())).toList();
        return Optional.of(
                new CommandOutbox.Try(
                        one.at(),
                        one.result(),
                        one.why(),
                        one.answer(),
                        untold.stream().allMatch(CommandOutbox.Try::begins)
                                ? untold.stream()
                                        .map(CommandOutbox.Try::begun)
                                        .min(Instant::compareTo)
                                        .orElse(one.begun())
                                : CommandOutbox.NOW,
                        true,
                        call.stream().allMatch(CommandOutbox.Try::lookedUp),
                        call.stream()
                                .flatMap(each -> each.matches().stream())
                                .distinct()
                                .limit(CommandOutbox.MOST_MATCHES)
                                .toList(),
                        one.outcomes()));
    }

    /**
     * The untold try of a group the planner may judge by itself: a window's group of this source,
     * held with nothing under way, whose newest try ended untold.
     *
     * @param group the group
     * @return its untold try; empty for any other group
     */
    static Optional<CommandOutbox.Try> judgeable(final CommandOutbox.Group group) {
        if (group.settles() || group.earlier() || !HeldSaveLines.stopped(group)) {
            return Optional.empty();
        }
        final Optional<CommandOutbox.Try> newest = newest(group);
        return newest.filter(UnknownOutcomes::untold);
    }

    /**
     * The untold try of a group the planner may send again by itself: one it may judge and that no
     * try ended untold before, so it is sent again on its own at most once. One that attaches a
     * file never is: its caller was told where the file lies and may have attached it anew, and a
     * second write would show it twice.
     *
     * @param group the group
     * @return its untold try; empty for any other group
     */
    static Optional<CommandOutbox.Try> resendable(final CommandOutbox.Group group) {
        return untoldTries(group) == 1 && !attaches(group) ? judgeable(group) : Optional.empty();
    }

    private static boolean attaches(final CommandOutbox.Group group) {
        return group.commands().stream()
                .anyMatch(
                        told ->
                                OutboxStates.attachment(told.changes().values())
                                        instanceof AttachmentEdit.Add);
    }

    /**
     * Whether a board read at the time given is trusted to show what a try that ended then wrote:
     * read, and now, at least the wait after it.
     *
     * @param tried when the try ended
     * @param readAt when the board's read began
     * @param clock the clock now is read from
     * @param wait the wait, as {@link #wait(Duration)} tells it
     * @return true once both lie past the wait
     */
    static boolean trusted(
            final Instant tried, final Instant readAt, final Clock clock, final Duration wait) {
        final Instant after = tried.plus(wait);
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
     * @param looks what the store shows of its commands, by their ids; one it cannot tell of is
     *     judged on the board alone
     * @return the judgment
     */
    static Judgment judge(
            final CommandOutbox.Group group,
            final Board board,
            final Instant readAt,
            final CommandOutbox.Try tried,
            final Map<String, Sought> looks) {
        final List<CommandOutbox.Told> open =
                group.commands().stream()
                        .filter(told -> told.state() != CommandOutbox.State.DONE)
                        .toList();
        if (open.isEmpty()) {
            return Judgment.held(Cause.UNSURE);
        }
        // The tracker tells a making by the second.
        final @Nullable Instant since =
                tried.begins()
                        ? tried.begun().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                        : null;
        if (!tried.matches().isEmpty()
                && open.stream().anyMatch(told -> !SETS.contains(told.kind()))) {
            return Judgment.held(Cause.ALIKE, tried.matches());
        }
        final List<String> items = new ArrayList<>();
        final List<Look> held = new ArrayList<>();
        final List<CommandOutbox.Told> stand = new ArrayList<>();
        final List<CommandOutbox.Told> unfinished = new ArrayList<>();
        final List<CommandOutbox.Told> missing = new ArrayList<>();
        for (final CommandOutbox.Told told : open) {
            final boolean create = !SETS.contains(told.kind());
            final @Nullable Sought sought = looks.get(told.id());
            final Look look =
                    create ? created(told, board, since, sought) : set(told, board, readAt, sought);
            switch (look.found()) {
                case ONE -> {
                    items.addAll(look.items());
                    stand.add(told);
                }
                case NONE -> missing.add(told);
                case UNFINISHED -> unfinished.add(told);
                default -> held.add(look);
            }
        }
        for (final Found worst : WORST) {
            if (held.stream().anyMatch(look -> look.found() == worst)) {
                return Judgment.held(
                        cause(worst),
                        held.stream()
                                .filter(look -> look.found() == worst)
                                .flatMap(look -> look.items().stream())
                                .distinct()
                                .limit(CommandOutbox.MOST_MATCHES)
                                .toList());
            }
        }
        if (missing.isEmpty() && unfinished.isEmpty()) {
            return new Judgment(
                    Verdict.WRITTEN,
                    List.copyOf(new java.util.LinkedHashSet<>(items)),
                    Cause.NONE,
                    List.of(),
                    Map.of(),
                    List.of());
        }
        if (tried.lookedUp()) {
            // The tracker's side looked to the end and could not rule the write out.
            return Judgment.held(Cause.LOOKED);
        }
        // What the save itself wrote moved these items on, so that is no change by someone else.
        final java.util.Set<String> own = new java.util.HashSet<>();
        stand.forEach(told -> own.add(Rebasing.target(OutboxStates.command(entry(told)))));
        unfinished.forEach(told -> own.addAll(told.judged().keySet()));
        if (over(missing, unfinished, own) || !unchanged(missing, board, own)) {
            // An item it was judged on moved since by someone else, or what moved it beside the
            // save's own part cannot be told: sent again, it would be written over that change
            // unseen.
            return Judgment.held(Cause.CHANGED);
        }
        final Map<String, Version> versions = new java.util.HashMap<>();
        for (final String id : own) {
            final @Nullable Version now = Rebasing.left(board, id);
            if (now != null) {
                versions.put(id, now);
            }
        }
        return new Judgment(
                Verdict.NOT_WRITTEN,
                List.of(),
                Cause.NONE,
                stand.stream().map(CommandOutbox.Told::id).toList(),
                versions,
                List.of());
    }

    /**
     * Whether what is missing of a save would write over a part of an item the save itself moved
     * on: that item's version tells no more whether a person changed the part since, and the outbox
     * keeps no value it held, so the person decides. A comment, a reason and a new item write over
     * nothing.
     */
    private static boolean over(
            final List<CommandOutbox.Told> missing,
            final List<CommandOutbox.Told> unfinished,
            final java.util.Set<String> own) {
        return missing.stream()
                        .filter(told -> SETS.contains(told.kind()))
                        .anyMatch(
                                told ->
                                        own.contains(told.target())
                                                || told.kind().equals("write")
                                                        && written(told.changes()).stream()
                                                                .anyMatch(own::contains))
                || unfinished.stream()
                        .filter(told -> told.kind().equals("write"))
                        .map(CommandOutbox.Told::changes)
                        .anyMatch(
                                changes ->
                                        changes.issueStates().size() > 1
                                                || !changes.storyStates().isEmpty()
                                                || !changes.workers().isEmpty()
                                                || !changes.priorities().isEmpty()
                                                || !changes.values().isEmpty());
    }

    /** The items whose values a write sets. */
    private static java.util.Set<String> written(final CommandOutbox.Changes changes) {
        final java.util.Set<String> items = new java.util.HashSet<>();
        items.addAll(changes.issueStates().keySet());
        items.addAll(changes.storyStates().keySet());
        items.addAll(changes.workers().keySet());
        items.addAll(changes.priorities().keySet());
        items.addAll(changes.values().keySet());
        return items;
    }

    private static Cause cause(final Found found) {
        return switch (found) {
            case MANY -> Cause.TWICE;
            case UNCOVERED -> Cause.UNCOVERED;
            case UNBEGUN -> Cause.UNBEGUN;
            case UNDATED -> Cause.UNDATED;
            case OLDER -> Cause.OLDER;
            case PARTLY -> Cause.PARTLY;
            case ALIKE -> Cause.ALIKE;
            default -> Cause.UNSURE;
        };
    }

    /**
     * Whether every item the commands were judged on stands on the board at the whole version it
     * was judged on, as a command begun before a stop must to wait again. A store checks a write
     * only at the parts it writes and reads, so a change elsewhere on the item, such as a link a
     * part of the untold write made, would not refuse a resend; this rule does. Only the items
     * judged are looked up, never the versions of the whole board. A comment is written over
     * nothing, so it is never kept back for a change.
     *
     * @param own the items the save itself moved on, which are not asked
     */
    private static boolean unchanged(
            final List<CommandOutbox.Told> open,
            final Board board,
            final java.util.Set<String> own) {
        final Map<String, String> judged = new java.util.HashMap<>();
        open.stream()
                .filter(told -> !told.kind().equals("comment"))
                .forEach(told -> judged.putAll(told.judged()));
        judged.keySet().removeAll(own);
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
     * How a held save stands.
     *
     * @param ending REFUSED when nothing of what is open was written, UNKNOWN while the planner
     *     tells by itself whether it was, HELD when a person decides
     * @param words the sentence for it, or empty where its reason's own words say why
     * @param matches the items like what it makes, none where none is known
     */
    record Ended(String ending, Optional<String> words, List<String> matches) {

        /** Copies the matches. */
        Ended {
            matches = List.copyOf(matches);
        }

        static Ended of(final String ending) {
            return new Ended(ending, Optional.empty(), List.of());
        }
    }

    /**
     * How a group stands that is refused or held: one whose write the tracker did not tell is being
     * looked up until a board read past the tracker's lag judged it, and is then left to the person
     * when that board cannot settle it, or when it ended so twice, each with its own words.
     *
     * @param group the group
     * @param board the board shown beside it, or null where none is
     * @param readAt when that board's read began, or empty when its store tells no time
     * @param clock the clock the wait is measured by
     * @param wait the wait after an untold try
     * @param looked what the planner's look for its commands showed, or empty before it looked
     * @return how it stands
     */
    static Ended ended(
            final CommandOutbox.Group group,
            final @Nullable Board board,
            final Optional<Instant> readAt,
            final Clock clock,
            final Duration wait,
            final java.util.function.Function<CommandOutbox.Try, Optional<Map<String, Sought>>>
                    looked) {
        final Optional<CommandOutbox.Try> untold = judgeable(group);
        if (untold.isEmpty()) {
            return Ended.of(
                    unwritten(group.commands(), group.tries())
                            ? SaveEnding.REFUSED
                            : SaveEnding.HELD);
        }
        final CommandOutbox.Try tried = untold.get();
        final String subject = subject(group, board);
        if (untoldTries(group) > 1) {
            return new Ended(
                    SaveEnding.HELD, Optional.of(Cause.AGAIN.words(subject)), tried.matches());
        }
        if (board != null && readAt.isPresent() && trusted(tried.at(), readAt.get(), clock, wait)) {
            final Optional<Map<String, Sought>> looks = looked.apply(tried);
            if (looks.isPresent()) {
                final Judgment judged = judge(group, board, readAt.get(), tried, looks.get());
                if (judged.verdict() == Verdict.NOT_WRITTEN && resendable(group).isEmpty()) {
                    return new Ended(
                            SaveEnding.HELD, Optional.of(Cause.UNSURE.words(subject)), List.of());
                }
                return judged.verdict() == Verdict.HELD
                        ? new Ended(
                                SaveEnding.HELD,
                                Optional.of(judged.words(subject)),
                                judged.matches())
                        : new Ended(
                                SaveEnding.UNKNOWN,
                                Optional.of(Cause.SETTLING.words(subject)),
                                List.of());
            }
        }
        // Not judged yet: a create sent again now may make its item twice.
        final Cause open =
                group.commands().stream().anyMatch(told -> mayStand(group, told))
                        ? Cause.UNTOLD
                        : Cause.LOOKING;
        return new Ended(SaveEnding.UNKNOWN, Optional.of(open.words(subject)), List.of());
    }

    /** Whether nothing that is open was written: refused first, and no try of it ended held. */
    private static boolean unwritten(
            final List<CommandOutbox.Told> commands, final List<CommandOutbox.Try> tries) {
        return commands.stream()
                        .map(CommandOutbox.Told::state)
                        .filter(
                                state ->
                                        state == CommandOutbox.State.REFUSED
                                                || state == CommandOutbox.State.HELD)
                        .findFirst()
                        .filter(state -> state == CommandOutbox.State.REFUSED)
                        .isPresent()
                && tries.stream()
                        .noneMatch(
                                tried ->
                                        tried.result() == CommandOutbox.State.HELD
                                                || tried.outcomes()
                                                        .containsValue(CommandOutbox.State.HELD));
    }

    /**
     * How one command of a refused or held group ended. One held that was surely never sent, as it
     * fell with one before it, is not sent; where the tries do not tell which of several was sent,
     * each is told as the save is, so none that may stand is told as not sent.
     *
     * @param told the command
     * @param group its group
     * @param save how the group stands
     * @return the command's ending
     */
    static String ending(
            final CommandOutbox.Told told, final CommandOutbox.Group group, final String save) {
        return switch (told.state()) {
            case DONE -> SaveEnding.SAVED;
            case QUEUED, IN_FLIGHT -> SaveEnding.NOT_SENT;
            case REFUSED -> SaveEnding.REFUSED;
            case HELD ->
                    !sent(told, group)
                            ? SaveEnding.NOT_SENT
                            : SaveEnding.REFUSED.equals(save) ? SaveEnding.HELD : save;
        };
    }

    private static boolean sent(final CommandOutbox.Told told, final CommandOutbox.Group group) {
        final java.util.Set<String> named = new java.util.HashSet<>();
        long single = 0;
        for (final CommandOutbox.Try tried : group.tries()) {
            named.addAll(tried.outcomes().keySet());
            if (tried.outcomes().get(told.id()) == CommandOutbox.State.HELD) {
                return true;
            }
            if (tried.outcomes().isEmpty() && tried.result() == CommandOutbox.State.HELD) {
                single++;
            }
        }
        final List<CommandOutbox.Told> stopped =
                group.commands().stream()
                        .filter(
                                each ->
                                        each.state() == CommandOutbox.State.HELD
                                                || each.state() == CommandOutbox.State.REFUSED)
                        .toList();
        final boolean first = stopped.getFirst().id().equals(told.id());
        if (group.tries().isEmpty()) {
            return first;
        }
        if (single == 0) {
            return false;
        }
        // One try is the first stopped command's, unless that one was refused or is named by a try
        // of several: then it is not known whose it is.
        final boolean ofFirst =
                stopped.getFirst().state() == CommandOutbox.State.HELD
                        && !named.contains(stopped.getFirst().id());
        return single > 1 || !ofFirst || first;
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
                    // Every story of a board stands in the project's own repository.
                    if (story.title().equals(title)) {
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
        return new HeldStanding(id, title, AnswerValues.text(link));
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
            final CommandOutbox.Told told,
            final Board board,
            final Instant readAt,
            final @Nullable Sought sought) {
        if (sought != null) {
            return sought.stands()
                    ? new Look(Found.ONE, List.of(told.target()))
                    : Look.of(sought.unfinished() ? Found.UNFINISHED : Found.NONE);
        }
        if (!told.changes().issueReasons().isEmpty() || !told.changes().storyReasons().isEmpty()) {
            // A reason is written as a comment: sent again, it would stand twice.
            return Look.of(Found.UNSURE);
        }
        if (HeldChanges.settled(told, board, Optional.of(readAt))
                        && !HeldChanges.passed(told, board, Optional.of(readAt))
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
                false,
                "",
                List.of());
    }

    /**
     * A command that makes something: found when its look finds it exactly once, made at or after
     * its try began.
     *
     * @param since when its try began, or null when that is not known
     * @param sought what the store shows of it, or null when it cannot tell
     */
    private static Look created(
            final CommandOutbox.Told told,
            final Board board,
            final @Nullable Instant since,
            final @Nullable Sought sought) {
        final CommandOutbox.Changes changes = told.changes();
        final java.util.@Nullable Set<String> alike = sought == null ? null : sought.alike();
        return switch (told.kind()) {
            case "createIssue" ->
                    changes.issues().size() != 1
                            ? Look.of(Found.UNSURE)
                            : finished(
                                    issue(board, changes.issues().getFirst(), since, alike),
                                    sought);
            case "createStory" ->
                    finished(story(board, changes.values().get("title"), since, alike), sought);
            case "createIdea" -> {
                final Look story = story(board, changes.values().get("title"), since, alike);
                if (sought != null) {
                    // Its issues hang under it: the store tells whether one of them lacks.
                    yield finished(story, sought);
                }
                final List<Look> looks = new ArrayList<>();
                looks.add(story);
                changes.issues().forEach(data -> looks.add(issue(board, data, since, null)));
                yield all(looks);
            }
            case "addUnlisted" -> added(board, told.target());
            // A board holds no comment, so only the store's own look covers one.
            case "comment" ->
                    sought == null || sought.comments() == null
                            ? Look.of(Found.UNCOVERED)
                            : found(
                                    sought.comments().stream()
                                            .map(at -> new Made(told.target(), at))
                                            .filter(each -> since == null || !older(each, since))
                                            .toList(),
                                    since);
            // The issue keeps what was added of a run: sent again, only the rest is written.
            case "figures" -> Look.of(Found.NONE);
            default -> Look.of(Found.UNSURE);
        };
    }

    /** An item found that lacks part of what its create writes is finished, never made again. */
    private static Look finished(final Look look, final @Nullable Sought sought) {
        return look.found() == Found.ONE && sought != null && sought.unfinished()
                ? Look.of(Found.UNFINISHED)
                : look;
    }

    /** The looks of the items one command makes, as one. */
    private static Look all(final List<Look> looks) {
        for (final Found worst : WORST) {
            if (looks.stream().anyMatch(look -> look.found() == worst)) {
                return new Look(
                        worst,
                        looks.stream()
                                .filter(look -> look.found() == worst)
                                .flatMap(look -> look.items().stream())
                                .toList());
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

    /**
     * Whether a comment or item was made longer before the try than the clocks may differ by, so it
     * is no part of the save.
     */
    private static boolean older(final Made made, final Instant since) {
        return made.created() != null && made.created().isBefore(since.minus(LAG));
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
            final Board board,
            final CommandOutbox.IssueData data,
            final @Nullable Instant since,
            final java.util.@Nullable Set<String> alike) {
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
        return edited(found(of(made, alike), since), made, since);
    }

    /** Those of the items that have the text looked for too, where the store told which have. */
    private static List<Made> of(
            final List<Made> made, final java.util.@Nullable Set<String> alike) {
        return alike == null
                ? made
                : made.stream().filter(each -> alike.contains(each.id())).toList();
    }

    private static Look story(
            final Board board,
            final @Nullable String title,
            final @Nullable Instant since,
            final java.util.@Nullable Set<String> alike) {
        final String repository = own(board);
        if (title == null) {
            return Look.of(Found.UNSURE);
        }
        if (!covers(board, repository)) {
            return Look.of(Found.UNCOVERED);
        }
        final List<Made> made = new ArrayList<>();
        for (final Story story : board.stories()) {
            // Every story of a board stands in the project's own repository.
            if (story.title().equals(title)) {
                made.add(new Made(story.id(), story.created()));
            }
        }
        unlisted(board, repository, title, made);
        return edited(found(of(made, alike), since), made, since);
    }

    private static void unlisted(
            final Board board, final String repository, final String title, final List<Made> made) {
        for (final UnlistedIssue issue : board.unlisted()) {
            if (issue.repository().equals(repository) && issue.title().equals(title)) {
                made.add(new Made(issue.id(), issue.created()));
            }
        }
    }

    /**
     * A create whose text no item has, beside an item of its title made since its try began: a
     * person may have edited the text of the item the try made, so it is never made again unasked.
     */
    private static Look edited(
            final Look look, final List<Made> made, final @Nullable Instant since) {
        if (look.found() != Found.NONE || since == null) {
            return look;
        }
        final List<String> newer =
                made.stream().filter(each -> !older(each, since)).map(Made::id).toList();
        return newer.isEmpty() ? look : new Look(Found.ALIKE, newer);
    }

    /** An item of the title looked for, with when it was made, if told. */
    private record Made(String id, @Nullable Instant created) {}

    /**
     * The items of the title made at or after the try began. A begin or a making not told means the
     * look cannot judge. An item of the title the tracker dates shortly before the try's begin
     * cannot be told from the try's own either, since the tracker's clock and the planner's need
     * not agree: none made since then leaves the create held rather than sent again.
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
            default -> new Look(Found.MANY, after);
        };
    }

    /**
     * Whether the board holds every open issue of a repository: one a tracker keeps, the repository
     * one of the project's, and the open issues outside the project all read.
     */
    private static boolean covers(final Board board, final String repository) {
        return board.tracked()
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
