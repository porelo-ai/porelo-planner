package org.fuin.porelo.planner.core.deputy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.fuin.porelo.planner.core.PlanReleases;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.ReleaseNeed;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.jspecify.annotations.Nullable;

/**
 * The certified keys a plan's deputy still draws: one for each run it takes until the plan ends,
 * and one at least while the plan runs, which is kept for its next start. Each has to be released
 * for the project's own repository, where Porelo settles a task that names none.
 */
public final class DeputyKeys {

    private DeputyKeys() {}

    /**
     * What a deputy's start needs released.
     *
     * @param ownRepository the project's own repository, or null where it is not known
     * @return the need
     */
    public static ReleaseNeed need(final @Nullable String ownRepository) {
        return new ReleaseNeed(ownRepository, false);
    }

    /**
     * How many deputies a plan starts over a time.
     *
     * @param left how long the plan runs
     * @return the number, 1 at least
     */
    public static int starts(final Duration left) {
        final Duration run = Duration.ofMinutes(OfferStarts.RUN_MINUTES);
        final long whole = left.dividedBy(run);
        final boolean rest = left.compareTo(run.multipliedBy(whole)) > 0;
        return (int) Math.max(1, whole + (rest ? 1 : 0));
    }

    /**
     * What the stock of a running plan still has to hold for its deputy.
     *
     * @param plan the plan
     * @param deputy its deputy as recorded
     * @param work the work rules
     * @param ownRepository the project's own repository, or null where it is not known
     * @param now the time
     * @return the keys, none for a plan that does not run or wants no deputy
     */
    public static ReleaseRepositories wanted(
            final Plan plan,
            final PlanDeputy deputy,
            final Work work,
            final @Nullable String ownRepository,
            final Instant now) {
        if (!plan.running() || DeputyRole.of(work) == null) {
            return ReleaseRepositories.NONE;
        }
        final int starts = starts(Duration.between(now, plan.bounds().end()));
        // The deputy that runs drew its key.
        return in(ownRepository, deputy.current() == null ? starts : Math.max(1, starts - 1));
    }

    /**
     * What the stock of each running plan still has to hold for its deputy.
     *
     * @param plans the project's plans; one that cannot be read is left out
     * @param deputies the plans' deputies as recorded
     * @param work the work rules
     * @param ownRepository the project's own repository, or null where it is not known
     * @param now the time
     * @return the keys, by the plan's id, of the plans that want any
     */
    public static Map<String, ReleaseRepositories> wanted(
            final List<Plans> plans,
            final Map<String, PlanDeputy> deputies,
            final Work work,
            final @Nullable String ownRepository,
            final Instant now) {
        if (DeputyRole.of(work) == null) {
            return Map.of();
        }
        final Map<String, ReleaseRepositories> wanted = new TreeMap<>();
        for (final Plans each : plans) {
            final @Nullable Plan plan;
            try {
                plan = each.plan();
            } catch (final RuntimeException unread) {
                continue;
            }
            if (plan != null && plan.running()) {
                wanted.put(
                        each.id(),
                        wanted(
                                plan,
                                deputies.getOrDefault(each.id(), PlanDeputy.NONE),
                                work,
                                ownRepository,
                                now));
            }
        }
        return wanted;
    }

    /**
     * What the release of a draft has to name with its deputy: the first start among its first
     * tasks, the restarts among the later ones.
     *
     * @param release what its stories and issues need
     * @param work the work rules, whose hours the plan is to run
     * @param ownRepository the project's own repository, or null where it is not known
     * @return the same where the plan wants no deputy
     */
    public static PlanReleases.DraftRelease added(
            final PlanReleases.DraftRelease release,
            final Work work,
            final @Nullable String ownRepository) {
        if (DeputyRole.of(work) == null) {
            return release;
        }
        final int starts = starts(PlanRules.of(work.plan()).duration());
        return new PlanReleases.DraftRelease(
                release.firstTasks() + 1,
                release.heldBack(),
                release.laterTasks() + starts - 1,
                release.repositories().plus(in(ownRepository, starts)),
                release.byPerson(),
                release.modes());
    }

    private static ReleaseRepositories in(final @Nullable String repository, final int keys) {
        return repository == null
                ? ReleaseRepositories.UNKNOWN
                : new ReleaseRepositories(Map.of(repository, keys), false, true);
    }
}
