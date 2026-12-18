package org.fuin.porelo.planner.core.features;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.fuin.porelo.planner.core.features.FeatureLocks.Feature;
import org.junit.jupiter.api.Test;

/** One hold per feature for every project's plans, taken, said anew and let go as they change. */
class FeatureHolderTest {

    private static final Instant T = Instant.parse("2026-01-01T12:00:00Z");

    private final FakeFeatureLocks locks = new FakeFeatureLocks();

    /** The looks asked for and not run yet. */
    private final Deque<Runnable> looks = new ArrayDeque<>();

    private final List<String> told = new ArrayList<>();

    private final List<Instant> alarms = new ArrayList<>();

    private Runnable alarm = () -> {};

    private final FeatureHolder holder =
            new FeatureHolder(
                    locks,
                    looks::add,
                    (when, then) -> {
                        alarms.add(when);
                        alarm = then;
                        return () -> alarm = () -> {};
                    },
                    told::add);

    private static PlansNow running(final int plans) {
        return new PlansNow(plans, 0, 0, List.of(), T, true);
    }

    /** No plan runs; a task at work and tasks that are over, by their keys. */
    private static PlansNow ended(final int working, final String... over) {
        return new PlansNow(0, 0, working, List.of(over), null, true);
    }

    private FeatureHolder.Place looked(
            final String project, final boolean here, final PlansNow now) {
        final FeatureHolder.Place place = holder.place(project, here);
        sees(place, now);
        return place;
    }

    private static void sees(final FeatureHolder.Place place, final PlansNow now) {
        place.reads(() -> now);
        place.look();
    }

    @Test
    void aRunningPlanHoldsTheHomeserverUntilItEndedAndItsLastTaskIsGone() {
        // Harm: the homeserver is taken out under a plan's tasks that still write over it, or can
        // never be taken out again.
        holder.listed(Map.of("p", Set.of("o1")), true);
        final FeatureHolder.Place place = looked("p", false, running(1));
        assertThat(locks.held)
                .as("held while the plan runs")
                .isEqualTo(Map.of(Feature.MATRIX, "1 running plan"));

        sees(place, ended(1));
        assertThat(locks.held).as("its task works on").containsValue("1 task of plans");
        sees(place, ended(0, "o1"));
        assertThat(locks.held).as("the ended task is still there").containsValue("1 task of plans");
        assertThat(locks.steps).as("never let go meanwhile").containsExactly("hold matrix");

        holder.listed(Map.of("p", Set.of()), false);
        assertThat(locks.held).as("let go with the last task").isEmpty();
    }

    @Test
    void anEndedTaskCountsWhilePorelosListWasNeverRead() {
        // Harm: a planner started before porelod lets the homeserver go under tasks it cannot see.
        looked("p", false, ended(0, "o1"));
        assertThat(locks.held).as("held while nothing is known").containsKey(Feature.MATRIX);

        holder.listed(Map.of("other", Set.of("o1")), true);
        assertThat(locks.held).as("let go once the list does not hold it").isEmpty();
    }

    @Test
    void theForgeIsHeldForAProjectThisComputerHostsAndNotForOneHostedElsewhere() {
        // Harm: this computer's forge is taken out under a plan whose tasks push to it, or is kept
        // for a project that never uses it.
        final FeatureHolder.Place elsewhere = looked("elsewhere", false, running(1));
        assertThat(locks.held.keySet())
                .as("a running plan of a project hosted elsewhere needs the homeserver alone")
                .containsExactly(Feature.MATRIX);

        looked("here", true, running(1));
        assertThat(locks.held)
                .as("one hosted here needs its forge too, the reason counting it alone")
                .isEqualTo(
                        Map.of(
                                Feature.MATRIX, "2 running plans",
                                Feature.FORGE, "1 running plan"));

        elsewhere.hostedHere(true);
        assertThat(locks.held).as("hosted here now").containsValue("2 running plans").hasSize(2);
    }

    @Test
    void severalProjectsShareOneHoldWhoseReasonFollowsThem() {
        // Harm: one project's end lets the homeserver go under another's plan.
        final FeatureHolder.Place one = looked("one", false, running(1));
        final FeatureHolder.Place two = looked("two", false, running(2));
        assertThat(locks.held).as("counted together").containsValue("3 running plans");

        one.close();
        assertThat(locks.held).as("still held for the other").containsValue("2 running plans");
        assertThat(locks.steps).as("one hold all along").containsExactly("hold matrix");
        two.close();
        assertThat(locks.held).as("let go with the last").isEmpty();
    }

    @Test
    void onlyAMissingHomeserverTakesItsNeedAway() {
        // Harm: a plan that cannot be read is taken for none and loses the homeserver.
        final FeatureHolder.Place place =
                looked("p", false, new PlansNow(0, 1, 0, List.of(), null, true));
        assertThat(locks.held).as("an unread plan may run").hasSize(1);
        sees(place, new PlansNow(1, 0, 0, List.of(), T, false));
        assertThat(locks.held).as("no homeserver to hold").isEmpty();
    }

    @Test
    void aLookThatFailsHoldsAndNeverThrows() {
        // Harm: a record that cannot be read stops a save or an opening, or lets go under a plan.
        final FeatureHolder.Place place = holder.place("p", false);
        place.reads(
                () -> {
                    throw new IllegalStateException("marker");
                });
        place.look();

        assertThat(locks.held).as("held for what may run").containsKey(Feature.MATRIX);
        assertThat(told).as("told").singleElement().asString().contains("marker");
    }

    @Test
    void aLookThatOutlastsItsProjectOrALaterLookChangesNothing() {
        // Harm: a removed project's need comes back and is held for ever; or an old look lets go
        // under the plan a release started meanwhile.
        final FeatureHolder.Place place = holder.place("p", false);
        place.reads(
                () -> {
                    // A later look, begun and stored while this one still reads.
                    sees(place, running(1));
                    return PlansNow.NONE;
                });
        place.look();
        assertThat(locks.held).as("the later look stands").containsKey(Feature.MATRIX);

        place.reads(
                () -> {
                    place.close();
                    return running(1);
                });
        place.look();
        assertThat(locks.held).as("a closed project needs nothing").isEmpty();
    }

    @Test
    void aRefusedHoldIsAskedForAgainAndToldOnce() {
        // Harm: a plan runs on unprotected after one refusal, or the log fills.
        locks.refusal = new FeatureLocks.BeingTakenOut();
        final FeatureHolder.Place place = looked("p", false, running(1));
        place.look();
        assertThat(told).as("one line").hasSize(1);

        locks.refusal = null;
        holder.listed(Map.of(), false);
        assertThat(locks.held).as("held once it can be").containsKey(Feature.MATRIX);
    }

    @Test
    void aReleaseIsRefusedWhileTheHomeserverIsTakenOutOrCannotBeChecked() {
        // Harm: a plan starts on a homeserver that is going.
        final FeatureHolder.Place place = looked("p", false, PlansNow.NONE);
        locks.refusal = new FeatureLocks.BeingTakenOut();
        assertThat(place.release()).as("going").isInstanceOf(FeatureHolder.Removed.class);
        locks.refusal = new FeatureLocks.CannotCheck("marker");
        assertThat(place.release()).as("unknown").isEqualTo(new FeatureHolder.Unknown("marker"));

        locks.refusal = null;
        place.look();
        assertThat(locks.held).as("a refused release leaves no need behind").isEmpty();

        locks.refusal = new FeatureLocks.NotInstalled();
        assertThat(place.release())
                .as("a homeserver with no lock file is nobody's to take out")
                .isInstanceOf(FeatureHolder.Releasing.class);
    }

    @Test
    void aReleaseHandsItsHoldToThePlanItStartedWithNoMomentBetween() {
        // Harm: the homeserver goes between a plan's start and the first look at it.
        final FeatureHolder.Place place = looked("p", false, PlansNow.NONE);
        final FeatureHolder.Releasing release = (FeatureHolder.Releasing) place.release();
        assertThat(locks.held).as("held").containsValue("1 plan being released");

        place.reads(() -> running(1));
        release.close();
        assertThat(locks.held).as("the plan's own").containsValue("1 running plan");
        assertThat(locks.steps).as("the one hold, never let go").containsExactly("hold matrix");
    }

    @Test
    void aReleaseHoldsTheForgeAsWellWhereThisComputerHostsTheProject() {
        // Harm: the forge is taken out while the released plan's stories are ordered.
        final FeatureHolder.Place here = looked("p", true, PlansNow.NONE);
        final FeatureHolder.Releasing release = (FeatureHolder.Releasing) here.release();
        assertThat(locks.held)
                .as("both, from the release's start")
                .isEqualTo(
                        Map.of(
                                Feature.MATRIX,
                                "1 plan being released",
                                Feature.FORGE,
                                "1 plan being released"));

        release.close();
        assertThat(locks.held).as("a release that started nothing needs nothing").isEmpty();

        final FeatureHolder.Place elsewhere = looked("q", false, PlansNow.NONE);
        elsewhere.release();
        assertThat(locks.held).as("hosted elsewhere").containsOnlyKeys(Feature.MATRIX);
    }

    @Test
    void aReleaseWhoseLastLookFailsStillEnds() {
        // Harm: one failure keeps the homeserver until the planner is stopped.
        final FeatureHolder.Place place = looked("p", false, PlansNow.NONE);
        final FeatureHolder.Releasing release = (FeatureHolder.Releasing) place.release();
        place.reads(
                () -> {
                    throw new AssertionError("marker");
                });
        assertThatThrownBy(release::close).as("the failure").hasMessage("marker");
        assertThat(locks.held).as("let go all the same").isEmpty();
    }

    @Test
    void aFailedReleaseLeavesAnothersHoldAndReason() {
        // Harm: a refused draft takes away the hold of the plan that runs beside it.
        looked("other", false, running(1));
        final FeatureHolder.Place place = looked("p", false, PlansNow.NONE);

        ((FeatureHolder.Releasing) place.release()).close();

        assertThat(locks.held).as("as before").containsValue("1 running plan").hasSize(1);
        assertThat(locks.steps).as("the one hold, never let go").containsExactly("hold matrix");
    }

    @Test
    void aPlansEndByTimeIsLookedAtThenByOneAlarm() {
        // Harm: an idle project's ended plan keeps the homeserver until the planner is restarted.
        final AtomicReference<PlansNow> now = new AtomicReference<>(running(1));
        final FeatureHolder.Place place = holder.place("p", false);
        place.reads(now::get);
        place.look();
        place.look();
        looked("q", false, new PlansNow(1, 0, 0, List.of(), T.plusSeconds(60), true));
        assertThat(alarms).as("one alarm, at the first end").containsExactly(T);

        now.set(PlansNow.NONE);
        alarm.run();
        looks.remove().run();
        assertThat(locks.held).as("the other plan alone").containsValue("1 running plan");
        assertThat(alarms).as("set anew").containsExactly(T, T.plusSeconds(60));
        assertThat(looks).as("no project looked at whose plan runs on").isEmpty();
    }

    @Test
    void theFirstListOfAConnectionLooksAtEveryOpenProjectOnce() {
        // Harm: a task that went while porelod was away keeps the homeserver for ever.
        final AtomicReference<PlansNow> now = new AtomicReference<>(running(1));
        final FeatureHolder.Place place = holder.place("p", false);
        place.reads(now::get);
        place.look();
        now.set(PlansNow.NONE);

        holder.listed(Map.of(), false);
        assertThat(looks).as("a later list").isEmpty();
        holder.listed(Map.of(), true);
        holder.listed(Map.of(), true);
        assertThat(looks).as("shared by both").hasSize(1);
        looks.remove().run();
        assertThat(locks.held).as("read anew").isEmpty();
    }

    @Test
    void aClosedHolderLetsGoAndHoldsNothingMore() {
        // Harm: a look or a release under way as the planner stops takes a hold nobody lets go.
        final FeatureHolder.Place place = looked("p", true, running(1));
        final FeatureHolder.Releasing release = (FeatureHolder.Releasing) place.release();
        holder.close();
        release.close();
        place.look();

        assertThat(locks.held).as("nothing held").isEmpty();
        assertThat(place.release()).as("no release").isInstanceOf(FeatureHolder.Unknown.class);
        assertThat(holder.place("q", true).release())
                .as("nor of another project")
                .isInstanceOf(FeatureHolder.Unknown.class);
    }
}
