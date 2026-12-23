package org.fuin.porelo.planner.core;

import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.jspecify.annotations.Nullable;

/**
 * The last build of each issue, kept as its runs' authors end and their work lands, and read for an
 * issue an older record holds only the build's offer of.
 */
final class IssueBuilds {

    private IssueBuilds() {}

    /**
     * The builds once a run is written: each author's end or landing new in it is the last build of
     * the issues it worked on. One that left no work behind, and one whose issue's work waits at
     * another task's place, changes nothing.
     *
     * @param builds the builds kept so far
     * @param before the run as it stood, or null for a new one
     * @param run the run as written
     * @return the builds
     */
    static Map<String, IssueBuild> after(
            final Map<String, IssueBuild> builds, final @Nullable Run before, final Run run) {
        final Map<String, IssueBuild> after = new LinkedHashMap<>(builds);
        for (final Offer offer : run.offers()) {
            final Offer stood =
                    before == null
                            ? null
                            : before.offers().stream()
                                    .filter(o -> o.id().equals(offer.id()))
                                    .findFirst()
                                    .orElse(null);
            if (stood != null && stood.task() == null && offer.task() != null) {
                takenOver(after, offer.id(), offer.task());
            }
            final Ended ended = offer.ended();
            if (stood == null
                    || ended == null
                    || !built(offer)
                    || stood.ended() != null && stood.ended().landed().equals(ended.landed())) {
                // An offer new in the run that ended already was carried from the run before it.
                continue;
            }
            for (final String issue : offer.binding().issues()) {
                final IssuePlace place = run.places().get(issue);
                if (place == null || place.task().equals(offer.task())) {
                    after.put(issue, next(after.get(issue), offer));
                }
            }
        }
        return after;
    }

    /**
     * The record whose issues go on in the tasks that left their work unpushed: each such task is
     * the last build of the issues it worked, though nothing of it arrived.
     *
     * @param snapshot the record
     * @param left the ended offers of those tasks
     * @return the record
     */
    static Snapshot goingOn(final Snapshot snapshot, final List<Offer> left) {
        if (left.isEmpty()) {
            return snapshot;
        }
        final Map<String, IssueBuild> builds = new LinkedHashMap<>(snapshot.builds());
        for (final Offer offer : left) {
            for (final String issue : offer.binding().issues()) {
                builds.put(issue, next(builds.get(issue), offer));
            }
        }
        return snapshot.withBuilds(builds);
    }

    /**
     * A started offer that goes on in a pull request another task opened is the last build of every
     * issue whose work that pull request holds, so a later rework goes on in its task.
     */
    private static void takenOver(
            final Map<String, IssueBuild> builds, final String offer, final String task) {
        final IssueBuild awaits =
                builds.values().stream()
                        .filter(build -> offer.equals(build.next()))
                        .findFirst()
                        .orElse(null);
        if (awaits != null && awaits.pullRequest() != null) {
            final String address = awaits.pullRequest();
            // Its task may have built an issue whose build names no pull request yet.
            builds.replaceAll(
                    (issue, build) ->
                            address.equals(build.pullRequest())
                                            || build.pullRequest() == null
                                                    && build.task().equals(awaits.task())
                                    ? build.at(address).takenOver(offer, task)
                                    : build);
        }
    }

    /**
     * The last build of an issue: the one kept, or, in a record written before builds were kept,
     * the last one a run still holds.
     *
     * @param snapshot the record
     * @param issue the issue
     * @return the build, or null for an issue with none known
     */
    static @Nullable IssueBuild of(final Snapshot snapshot, final String issue) {
        final IssueBuild kept = snapshot.builds().get(issue);
        if (kept != null) {
            return kept;
        }
        IssueBuild last = null;
        Instant since = Instant.MIN;
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                if (!offer.binding().issues().contains(issue) || !built(offer)) {
                    continue;
                }
                final Instant began =
                        Instant.parse(Objects.requireNonNullElse(offer.since(), run.since()));
                if (!began.isBefore(since)) {
                    last = next(last, offer);
                    since = began;
                }
            }
        }
        return last;
    }

    /**
     * The last build of an issue an offer may go on with: one in the repository given, since a task
     * works in its own repository alone.
     *
     * @param snapshot the record
     * @param issue the issue
     * @param repository the repository the offer works in
     * @return the build, or null for an issue with none there
     */
    static @Nullable IssueBuild of(
            final Snapshot snapshot, final String issue, final String repository) {
        final IssueBuild build = of(snapshot, issue);
        return build != null && build.repository().equals(repository) ? build : null;
    }

    /**
     * Every commit a task's work is known to have landed as, so a later run of the same task never
     * takes an earlier run's landing for its own.
     *
     * @param snapshot the record
     * @param task the task's name
     * @return the commits
     */
    static Set<String> landed(final Snapshot snapshot, final String task) {
        final Set<String> commits = new HashSet<>();
        snapshot.builds().values().stream()
                .filter(build -> build.task().equals(task))
                .flatMap(build -> build.landed().stream())
                .forEach(landing -> commits.add(landing.commit()));
        for (final Run run : snapshot.runs().values()) {
            for (final Offer offer : run.offers()) {
                final Ended ended = offer.ended();
                if (ended != null && task.equals(offer.task())) {
                    ended.landed().forEach(landing -> commits.add(landing.commit()));
                }
            }
        }
        return commits;
    }

    /** Whether an offer is an author's that ended and left work behind: done, or landed. */
    static boolean built(final Offer offer) {
        final Ended ended = offer.ended();
        return offer.binding().role().pushesWork()
                && offer.task() != null
                && ended != null
                && (!ended.landed().isEmpty()
                        || WorkEnds.judge(
                                        false,
                                        WorkEnds.Outcome.of(
                                                ended.finished(),
                                                ended.unpushed(),
                                                ended.outcome()),
                                        ended.answer())
                                instanceof WorkEnds.Done);
    }

    private static IssueBuild next(final @Nullable IssueBuild kept, final Offer offer) {
        final String task = Objects.requireNonNull(offer.task(), "a build's task");
        final List<NextStep.Landing> landed =
                Objects.requireNonNull(offer.ended(), "a build's end").landed();
        return kept != null && kept.task().equals(task)
                ? kept.goneOn(offer.id(), landed)
                : new IssueBuild(
                        offer.id(), task, offer.binding().repository(), landed, null, false);
    }
}
