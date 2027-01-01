package org.fuin.porelo.planner.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.fuin.porelo.planner.core.porelo.LiveTasks;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.StartPlaces;
import org.fuin.porelo.planner.core.work.Claim;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.jspecify.annotations.Nullable;

/**
 * Decides where the rework of an issue starts by the pull request that holds its last build, as
 * Porelo answers it right before the Start: while it is open, the task that built it goes on there,
 * or a new task where that one is gone or somebody else's commit stands on the branch; where none
 * is known, the task goes on while it stands, as after an approval that only pushed its branch;
 * once it is merged, a new task starts from main; where it is closed or cannot be told, nothing
 * starts and the person is asked, whose own start of the issue then begins from main. An answer
 * that cannot be read is asked for again. No lock is held while Porelo is asked, and no answer is
 * kept for a later try.
 */
public final class ReworkPlaces implements StartPlaces {

    /** Porelo's reasons where it finds no task of the name it is asked by. */
    private static final Set<String> UNFOUND = Set.of("NotInProject", "NoSuchPush");

    /** What became of a pull request the person is asked about, as the screen is told it. */
    private static final String CLOSED = "CLOSED";

    private static final String UNKNOWN = "UNKNOWN";

    /** The rework asks for what the task of the build cannot change to. */
    static final String OTHER_CHOICE = "OTHER_CHOICE";

    private final String project;
    private final Supplier<WorkRun> work;
    private final PlaceReviews reviews;
    private final LiveTasks tasks;
    private final Clock clock;
    private final Duration pause;

    /** When Porelo is asked again for an offer that waits. */
    private final Map<String, Instant> next = new ConcurrentHashMap<>();

    /** The task of each offer let go to its Start in this life of the planner. */
    private final Map<String, String> let = new ConcurrentHashMap<>();

    /** The head each offer was last let go at, and that of those refused there. */
    private final Map<String, String> heads = new ConcurrentHashMap<>();

    private final Map<String, String> refused = new ConcurrentHashMap<>();

    /** The offers whose start in a pull request Porelo refused since that has ended. */
    private final Set<String> over = ConcurrentHashMap.newKeySet();

    /**
     * @param project the project's name
     * @param work gives the project's runs, read anew at each call
     * @param reviews what is open at a place
     * @param tasks the tasks that stand now
     * @param clock tells the time a wait is measured by
     * @param pause how long an offer that waits is not asked for again
     */
    public ReworkPlaces(
            final String project,
            final Supplier<WorkRun> work,
            final PlaceReviews reviews,
            final LiveTasks tasks,
            final Clock clock,
            final Duration pause) {
        this.project = project;
        this.work = work;
        this.reviews = reviews;
        this.tasks = tasks;
        this.clock = clock;
        this.pause = pause;
    }

    /** What the pull request of a build says of a rework. */
    private sealed interface Found {
        /** It is open, so its task goes on there. */
        record Open(@Nullable String address, String head) implements Found {}

        /** None is known and the task still stands, so it goes on there. */
        record Standing() implements Found {}

        /**
         * It is open, or nobody can tell but Porelo's Start, and its task cannot go on there, so a
         * new one does.
         */
        record Elsewhere(String address, boolean open) implements Found {}

        /** It is merged, or the person left it behind, so a new task starts from main. */
        record Merged() implements Found {}

        /** It is closed, or nobody can tell what became of it. */
        record Ended(String became, String why) implements Found {}

        /** Nothing starts until another answer comes. */
        record Waits(String reason, String why) implements Found {}
    }

    @Override
    public At at(final OfferStarts.Candidate candidate) {
        final String offer = candidate.offered().offer();
        final Snapshot snapshot = work.get().snapshot();
        final BuildStarts.Subject subject = BuildStarts.subject(snapshot, offer);
        if (subject == null) {
            return new At.Here(candidate);
        }
        let.remove(offer);
        forgetOver(snapshot);
        if (subject.builds().values().stream().allMatch(IssueBuild::anew)) {
            // The person was told that their start begins from main, whatever becomes of the task
            // and its pull request meanwhile.
            return here(candidate, work.get().buildStarts().startsAnew(subject), null, null);
        }
        for (final String task : subject.tasks()) {
            if (BuildStarts.busy(snapshot, task, offer, let)) {
                // Two reworks of one task never run at once; this one is judged once that ended.
                return new At.Later();
            }
        }
        if (subject.atGate()) {
            final At other = another(candidate, subject);
            if (other != null) {
                return other;
            }
            let.put(offer, subject.tasks().iterator().next());
            return new At.Here(candidate);
        }
        final Claim claim = subject.offer().claim();
        if (claim != null && claim.owedBack()) {
            return new At.Owed();
        }
        final Instant again = next.get(offer);
        if (again != null && clock.instant().isBefore(again)) {
            return new At.Later();
        }
        return decide(candidate, subject);
    }

    /**
     * The tasks that stand and that a start of a story's issues would go on in, judged now as right
     * before its Start, before any offer of it exists. Nothing is written or kept.
     *
     * @param story the story the start is for
     * @param repository the repository it works in
     * @param issues its issues there
     * @return the tasks' names, none where each starts in a new task, where nothing would start, or
     *     where an answer of Porelo is missing or not whole
     */
    public List<String> goesOnIn(
            final String story, final String repository, final List<String> issues) {
        final Snapshot kept = work.get().snapshot();
        final Run old = kept.runs().get(StartOrders.key(kept, story, Start.NONE));
        final Snapshot snapshot = kept.withBuilds(BuildStarts.leftBehind(kept, old, issues));
        final List<String> tasks = new ArrayList<>();
        for (final List<String> together : BuildStarts.apart(snapshot, repository, issues)) {
            final List<IssueBuild> builds = new ArrayList<>();
            for (final String issue : together) {
                final IssueBuild build = IssueBuilds.of(snapshot, issue, repository);
                if (build != null) {
                    builds.add(build);
                }
            }
            if (builds.stream().allMatch(IssueBuild::anew)) {
                continue;
            }
            final String task = builds.getFirst().task();
            final Found found = found(null, task, builds);
            if (found instanceof Found.Waits) {
                return List.of();
            }
            if (found instanceof Found.Open || found instanceof Found.Standing) {
                tasks.add(task);
            }
        }
        return List.copyOf(tasks);
    }

    private At decide(final OfferStarts.Candidate candidate, final BuildStarts.Subject subject) {
        final String offer = candidate.offered().offer();
        final List<Found> all = new ArrayList<>();
        for (final String task : subject.tasks()) {
            final List<IssueBuild> builds =
                    subject.builds().values().stream()
                            .filter(build -> build.task().equals(task))
                            .toList();
            all.add(judged(offer, found(refused.get(offer), task, builds), builds));
        }
        for (final Found found : all) {
            if (found instanceof Found.Waits waits) {
                next.put(offer, clock.instant().plus(pause));
                work.get().buildStarts().waits(offer, waits.reason(), waits.why());
                return new At.Later();
            }
        }
        next.remove(offer);
        over.remove(offer);
        final BuildStarts starts = work.get().buildStarts();
        if (all.stream().allMatch(Found.Merged.class::isInstance)) {
            return here(candidate, starts.startsAnew(subject), null, null);
        }
        if (subject.ofOneTask()
                && (all.getFirst() instanceof Found.Standing
                        || all.getFirst() instanceof Found.Open)) {
            final At other = another(candidate, subject);
            if (other != null) {
                return other;
            }
        }
        if (subject.ofOneTask() && all.getFirst() instanceof Found.Standing) {
            final String task = subject.tasks().iterator().next();
            heads.remove(offer);
            final At at = here(candidate, noPlace(starts.goesOn(subject, null)), task, null);
            if (at instanceof At.Here) {
                let.put(offer, task);
            }
            return at;
        }
        if (subject.ofOneTask() && all.getFirst() instanceof Found.Open open) {
            final String task = subject.tasks().iterator().next();
            final At at = here(candidate, starts.goesOn(subject, open.address()), task, null);
            if (at instanceof At.Here) {
                let.put(offer, task);
                heads.put(offer, open.head());
            }
            return at;
        }
        if (subject.ofOneTask() && all.getFirst() instanceof Found.Elsewhere elsewhere) {
            final At at =
                    here(
                            candidate,
                            starts.goesOnIn(subject, elsewhere.address()),
                            null,
                            elsewhere.address());
            if (at instanceof At.Here) {
                let.put(offer, subject.tasks().iterator().next());
            }
            return at;
        }
        final Found.Ended ended =
                all.stream()
                        .filter(Found.Ended.class::isInstance)
                        .map(Found.Ended.class::cast)
                        .findFirst()
                        .orElseGet(
                                () ->
                                        new Found.Ended(
                                                UNKNOWN,
                                                "its issues were not all built in one task, so they"
                                                        + " do not go on together"));
        starts.refuses(offer, ended.became(), ended.why());
        return new At.Never(ended.why());
    }

    /**
     * Where a rework does not go on in its task though it could, since the person asked for what
     * that task cannot change to and is asked. Null where it goes on.
     */
    private @Nullable At another(
            final OfferStarts.Candidate candidate, final BuildStarts.Subject subject) {
        final BuildStarts starts = work.get().buildStarts();
        final String why = starts.notItsTasks(subject);
        if (why == null) {
            return null;
        }
        starts.refuses(subject.offer().id(), OTHER_CHOICE, why);
        return new At.Never(why);
    }

    /**
     * The offer as it is sent to Start where its task has no pull request: with no place, since
     * Porelo refuses a pull request that is not there and takes no place as the task's own work.
     */
    private static @Nullable Offered noPlace(final @Nullable Offered kept) {
        return kept == null
                ? null
                : new Offered(kept.offer(), kept.task().standing(kept.task().lead(), true, null));
    }

    /** What was found, unless Porelo refused a start there since the pull request has ended. */
    private Found judged(final String offer, final Found found, final List<IssueBuild> builds) {
        if (!(found instanceof Found.Elsewhere elsewhere) || !over.contains(offer)) {
            return found;
        }
        final String said = "the pull request " + elsewhere.address();
        if (elsewhere.open()) {
            over.remove(offer);
            return new Found.Waits(
                    WorkRun.PLACE_UNREADABLE,
                    said + " ended by one answer and is open by another, so nothing starts");
        }
        return left(builds, new Found.Ended(UNKNOWN, untold(said, "it has ended")));
    }

    /** The candidate as its offer was kept, or a wait where the record changed meanwhile. */
    private static At here(
            final OfferStarts.Candidate candidate,
            final @Nullable Offered kept,
            final @Nullable String task,
            final @Nullable String goesOnIn) {
        return kept == null
                ? new At.Later()
                : new At.Here(
                        new OfferStarts.Candidate(
                                kept,
                                task,
                                candidate.run(),
                                candidate.pressed(),
                                candidate.barred(),
                                candidate.plan(),
                                goesOnIn,
                                candidate.display()));
    }

    /**
     * Asks Porelo for the pull request of a build: by its task, then by the address kept. It writes
     * nothing.
     *
     * @param anothers the head a start was refused at for a commit of somebody else, or null
     */
    private Found found(
            final @Nullable String anothers, final String task, final List<IssueBuild> builds) {
        final String said = "the pull request of task " + task;
        final ReviewOpen own;
        try {
            own = reviews.open(project, RunPlace.own(), task);
        } catch (final PlaceReviews.Refused none) {
            return switch (none.refusal()) {
                case "NoPullRequest" -> byAddress(task, builds);
                case "PlaceUnreadable" ->
                        UNFOUND.contains(String.valueOf(none.reason()))
                                ? unfound(said, none, task, builds)
                                : unread(said, none);
                case "HeadNotInGate" -> {
                    final String kept = address(builds);
                    // Open or ended is not said; Start refuses one that has ended.
                    yield kept == null
                            ? elsewhere(null, said + " holds a commit of somebody else")
                            : left(builds, new Found.Elsewhere(kept, false));
                }
                default -> left(builds, new Found.Ended(UNKNOWN, untold(said, none.refusal())));
            };
        } catch (final TaskRecords.Unanswered none) {
            return unread(said, none);
        }
        final Found ended = ended(said, own, builds);
        if (ended != null) {
            return ended;
        }
        final String head = own.head();
        if (head == null) {
            return new Found.Waits(WorkRun.PLACE_UNREADABLE, said + " names no head");
        }
        final String address = own.pullRequest() == null ? address(builds) : own.pullRequest();
        if (head.equals(anothers)) {
            return elsewhere(address, said + " holds a commit of somebody else");
        }
        try {
            if (!tasks.names(project).contains(task)) {
                return elsewhere(address, said + " is open, but the task is gone");
            }
        } catch (final TaskRecords.Unanswered none) {
            return unread("the list of tasks", none);
        }
        return new Found.Open(own.pullRequest(), head);
    }

    /**
     * Where Porelo finds no task of that name: a removed one's pull request is open or ended, which
     * only Start can say, by the address kept. A task that is listed still stands.
     */
    private Found unfound(
            final String said,
            final PlaceReviews.Refused none,
            final String task,
            final List<IssueBuild> builds) {
        try {
            if (tasks.names(project).contains(task)) {
                return unread(said, none);
            }
        } catch (final TaskRecords.Unanswered unlisted) {
            return unread("the list of tasks", unlisted);
        }
        final String address = address(builds);
        return address == null
                ? standing(task, builds)
                : left(builds, new Found.Elsewhere(address, false));
    }

    /** The address kept with a task's builds, or null where none is known. */
    private static @Nullable String address(final List<IssueBuild> builds) {
        return builds.stream()
                .map(IssueBuild::pullRequest)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /** A new task in the open pull request, or a wait where nobody named its address. */
    private static Found elsewhere(final @Nullable String address, final String why) {
        return address == null
                ? changed(why + " and its address is not known")
                : new Found.Elsewhere(address, true);
    }

    private Found byAddress(final String task, final List<IssueBuild> builds) {
        final String address = address(builds);
        if (address == null) {
            return standing(task, builds);
        }
        final String said = "the pull request " + address;
        final ReviewOpen kept;
        try {
            kept = reviews.open(project, new RunPlace(null, address, null), task);
        } catch (final PlaceReviews.Refused none) {
            return switch (none.refusal()) {
                case "PlaceUnreadable" -> unread(said, none);
                // Open or ended is not said; Start refuses one that has ended.
                case "HeadNotInGate" -> left(builds, new Found.Elsewhere(address, false));
                default -> left(builds, new Found.Ended(UNKNOWN, untold(said, none.refusal())));
            };
        } catch (final TaskRecords.Unanswered none) {
            return unread(said, none);
        }
        final Found ended = ended(said, kept, builds);
        return ended != null ? ended : new Found.Elsewhere(address, true);
    }

    /** Where no pull request of a build is known: its task goes on, or the person is asked. */
    private Found standing(final String task, final List<IssueBuild> builds) {
        final boolean stands;
        try {
            stands = tasks.names(project).contains(task);
        } catch (final TaskRecords.Unanswered none) {
            return unread("the list of tasks", none);
        }
        final Found gone =
                left(
                        builds,
                        new Found.Ended(
                                UNKNOWN,
                                "no pull request of task "
                                        + task
                                        + " is known and the task is gone; a start of yours begins"
                                        + " from main, without the work already built"));
        return stands && gone instanceof Found.Ended ? new Found.Standing() : gone;
    }

    /** What a read pull request says but that it is open, or null where it is. */
    private static @Nullable Found ended(
            final String said, final ReviewOpen answer, final List<IssueBuild> builds) {
        if (!answer.complete()) {
            return new Found.Waits(
                    WorkRun.PLACE_UNREADABLE, said + " cannot be read whole: " + answer.reason());
        }
        return switch (answer.decision()) {
            case OPEN, APPROVED -> null;
            case MERGED -> new Found.Merged();
            case CLOSED -> left(builds, new Found.Ended(CLOSED, said + " was closed unmerged"));
            case RETURNED, REJECTED, LANDED ->
                    left(builds, new Found.Ended(UNKNOWN, untold(said, answer.decision().name())));
        };
    }

    /** Takes the person's start as the decision to begin from main, asked for before. */
    private static Found left(final List<IssueBuild> builds, final Found found) {
        return builds.stream().allMatch(IssueBuild::anew) ? new Found.Merged() : found;
    }

    private static Found changed(final String why) {
        return new Found.Waits(WorkRun.PLACE_CHANGED, why + ", so nothing starts");
    }

    private static Found unread(final String said, final TaskRecords.Unanswered none) {
        return new Found.Waits(
                WorkRun.PLACE_UNREADABLE,
                said
                        + " cannot be read, so nothing starts"
                        + (none instanceof PlaceReviews.Refused refusal
                                ? ": "
                                        + refusal.refusal()
                                        + (refusal.reason() == null ? "" : " " + refusal.reason())
                                : ""));
    }

    private static String untold(final String said, final String answer) {
        return "what became of " + said + " cannot be told: " + answer;
    }

    /** Drops what is kept of every offer that waits no more: started, ended or void. */
    private void forgetOver(final Snapshot snapshot) {
        final Set<String> waiting =
                snapshot.runs().values().stream()
                        .flatMap(run -> run.offers().stream())
                        .filter(
                                offer ->
                                        offer.status().equals("OFFERED")
                                                && offer.startRefusal() == null)
                        .map(Offer::id)
                        .collect(Collectors.toSet());
        for (final Map<String, ?> kept : List.of(next, let, heads, refused)) {
            kept.keySet().retainAll(waiting);
        }
        over.retainAll(waiting);
    }

    @Override
    public void notStarted(final String offer) {
        let.remove(offer);
    }

    @Override
    public void gone(final String offer) {
        let.remove(offer);
        heads.remove(offer);
        // Asked again at once, a forge that still answers it as open would be asked without end.
        next.put(offer, clock.instant().plus(pause));
    }

    @Override
    public void anothers(final String offer) {
        let.remove(offer);
        final String head = heads.remove(offer);
        if (head != null) {
            refused.put(offer, head);
        }
    }

    @Override
    public Again refused(
            final String offer,
            final String name,
            final @Nullable String reason,
            final String words) {
        let.remove(offer);
        if ("pull_request_ended".equals(reason)) {
            over.add(offer);
            return Again.NOW;
        }
        if ("pull_request_moved".equals(reason)) {
            return Again.LATER;
        }
        if (name.equals("BranchTaken") || name.equals("PlaceUnreadable")) {
            next.put(offer, clock.instant().plus(pause));
            work.get()
                    .buildStarts()
                    .waits(
                            offer,
                            name.equals("PlaceUnreadable")
                                    ? WorkRun.PLACE_UNREADABLE
                                    : WorkRun.PLACE_CHANGED,
                            // The words go to the log, which names the refusal where Porelo gave
                            // none.
                            words.isBlank() ? "Porelo refused the start: " + name + "." : words);
            return Again.LATER;
        }
        return Again.NEVER;
    }
}
