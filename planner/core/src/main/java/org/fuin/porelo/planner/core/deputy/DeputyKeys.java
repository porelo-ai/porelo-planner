package org.fuin.porelo.planner.core.deputy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.fuin.porelo.planner.core.AssistantRules;
import org.fuin.porelo.planner.core.PlanReleases;
import org.fuin.porelo.planner.core.Plans;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.ReleaseNeed;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.porelo.StartRule;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;

/**
 * The certified keys a plan's deputy and its assistant still draw: one for each run it takes until
 * the plan ends, and for the deputy one at least while the plan runs, which is kept for its next
 * start. Each has to be released for the project's own repository, where Porelo settles a task that
 * names none.
 */
public final class DeputyKeys {

    private static final Duration RUN = Duration.ofMinutes(OfferStarts.RUN_MINUTES);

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
     * How often a plan's standing task starts over a time: each run ends at its time limit, and the
     * last one is replaced an interval before the plan's end, where its certificate ends too.
     *
     * @param left how long the plan runs
     * @param interval how long before its certificate's end a task is replaced
     * @return the number, 1 at least
     */
    public static int starts(final Duration left, final Duration interval) {
        final int runs = runs(left);
        final Duration last = left.minus(RUN.multipliedBy(runs - 1L));
        return last.compareTo(interval) > 0 ? runs + 1 : runs;
    }

    /** How many runs of full length cover a time, 1 at least. */
    private static int runs(final Duration left) {
        final long whole = left.dividedBy(RUN);
        final boolean rest = left.compareTo(RUN.multipliedBy(whole)) > 0;
        return (int) Math.max(1, whole + (rest ? 1 : 0));
    }

    /**
     * Whether an empty stock of a plan may still wait for its first keys: they are certified only
     * after the release, and no task of the plan drew one yet. Judged by the record alone, so a
     * planner started anew says the same.
     *
     * @param plan the plan
     * @param record the work record
     * @param wait how long after its release a plan's keys are waited for
     * @param now the time
     * @return whether they may still come
     */
    public static boolean firstToCome(
            final Plan plan, final Snapshot record, final Duration wait, final Instant now) {
        return plan.running()
                && !now.isBefore(plan.started())
                && now.isBefore(plan.started().plus(wait))
                && !drew(record.deputies().get(plan.id()))
                && !drew(record.assistants().get(plan.id()))
                && record.runs().values().stream()
                        .filter(run -> plan.id().equals(run.plan()))
                        .flatMap(run -> run.offers().stream())
                        .noneMatch(DeputyKeys::drew);
    }

    private static boolean drew(final @Nullable PlanDeputy task) {
        return task != null
                && (!task.ran().isEmpty()
                        || task.current() != null && task.current().task() != null);
    }

    /** Whether an offer's task came from the plan's stock; one the person pressed for did not. */
    private static boolean drew(final Offer offer) {
        return offer.task() != null
                && StartRule.drawn(offer.binding().role(), offer.arguments().mode());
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
        final int starts =
                starts(Duration.between(now, plan.bounds().end()), work.deputy().interval());
        // The deputy that runs drew its key.
        return in(ownRepository, deputy.current() == null ? starts : Math.max(1, starts - 1));
    }

    /**
     * What the stock of a running plan still has to hold for its deputy and its assistant.
     *
     * @param plan the plan
     * @param record the work record
     * @param work the work rules
     * @param ownRepository the project's own repository, or null where it is not known
     * @param now the time
     * @return the keys, none for a plan that does not run or wants neither
     */
    public static ReleaseRepositories wanted(
            final Plan plan,
            final Snapshot record,
            final Work work,
            final @Nullable String ownRepository,
            final Instant now) {
        return wanted(
                        plan,
                        record.deputies().getOrDefault(plan.id(), PlanDeputy.NONE),
                        work,
                        ownRepository,
                        now)
                .plus(assistant(plan, record, work, ownRepository, now));
    }

    /** None is kept beside the one that runs: no plan waits for its assistant. */
    private static ReleaseRepositories assistant(
            final Plan plan,
            final Snapshot record,
            final Work work,
            final @Nullable String ownRepository,
            final Instant now) {
        if (!plan.running() || AssistantRole.of(work) == null) {
            return ReleaseRepositories.NONE;
        }
        final int starts =
                starts(Duration.between(now, plan.bounds().end()), AssistantRules.INTERVAL);
        final PlanDeputy kept = record.assistants().getOrDefault(plan.id(), PlanDeputy.NONE);
        final int left = kept.current() == null ? starts : starts - 1;
        return left == 0 ? ReleaseRepositories.NONE : in(ownRepository, left);
    }

    /**
     * What the stock of each running plan still has to hold for its deputy and its assistant.
     *
     * @param plans the project's plans; one that cannot be read is left out
     * @param record the work record
     * @param work the work rules
     * @param ownRepository the project's own repository, or null where it is not known
     * @param now the time
     * @return the keys, by the plan's id, of the plans that want any
     */
    public static Map<String, ReleaseRepositories> wanted(
            final List<Plans> plans,
            final Snapshot record,
            final Work work,
            final @Nullable String ownRepository,
            final Instant now) {
        if (kinds(work) == 0) {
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
                wanted.put(each.id(), wanted(plan, record, work, ownRepository, now));
            }
        }
        return wanted;
    }

    /**
     * What the stock of a running plan has to keep before its assistant may draw from it: a key for
     * each task of the plan's open work that waits for one, for each reading and rework still
     * allowed, and those its deputy still draws where it is switched on.
     *
     * @param plan the plan
     * @param record the work record
     * @param board the board as it stands
     * @param work the work rules
     * @param now the time
     * @return the keys
     */
    public static ReleaseRepositories beforeAssistant(
            final Plan plan,
            final Snapshot record,
            final Board board,
            final Work work,
            final Instant now) {
        final PlanDeputy deputy = record.deputies().getOrDefault(plan.id(), PlanDeputy.NONE);
        ReleaseRepositories wanted =
                deputy.on()
                        ? wanted(plan, deputy, work, ReleaseRepositories.ownRepository(board), now)
                        : ReleaseRepositories.NONE;
        for (final Run run : record.runs().values()) {
            if (plan.id().equals(run.plan())) {
                wanted =
                        wanted.plus(ReleaseRepositories.of(run, board, work))
                                .plus(PlanReleases.later(run, board, work));
            }
        }
        return wanted;
    }

    /**
     * What the release of a draft has to name with its deputy and its assistant, whether or not the
     * deputy is switched on with it: every start of each until the plan ends.
     *
     * @param release what its stories and issues need
     * @param work the work rules, whose hours the plan is to run
     * @param ownRepository the project's own repository, or null where it is not known
     * @return the same where the plan wants neither
     */
    public static PlanReleases.DraftRelease added(
            final PlanReleases.DraftRelease release,
            final Work work,
            final @Nullable String ownRepository) {
        if (kinds(work) == 0) {
            return release;
        }
        final Duration time = PlanRules.of(work.plan()).duration();
        // The last one is replaced before the plan's end, or a key is kept beside it all the same.
        final int deputy = DeputyRole.of(work) == null ? 0 : runs(time) + 1;
        final int assistant =
                AssistantRole.of(work) == null ? 0 : starts(time, AssistantRules.INTERVAL);
        return new PlanReleases.DraftRelease(
                release.firstTasks(),
                release.heldBack(),
                release.laterTasks(),
                deputy,
                assistant,
                release.repositories().plus(in(ownRepository, deputy + assistant)),
                release.byPerson(),
                release.modes());
    }

    /** How many kinds of standing tasks a plan has by the work rules. */
    private static int kinds(final Work work) {
        return (DeputyRole.of(work) == null ? 0 : 1) + (AssistantRole.of(work) == null ? 0 : 1);
    }

    private static ReleaseRepositories in(final @Nullable String repository, final int keys) {
        return repository == null
                ? ReleaseRepositories.UNKNOWN
                : new ReleaseRepositories(Map.of(repository, keys), false, true);
    }
}
