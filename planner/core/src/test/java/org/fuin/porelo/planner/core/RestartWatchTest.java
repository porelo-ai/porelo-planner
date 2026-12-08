package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.fuin.porelo.planner.core.RestartWatch.Decision;
import org.junit.jupiter.api.Test;

/** When a service planner ends to be started anew. */
class RestartWatchTest {

    private Optional<String> executable = Optional.of("size 10 time 1");
    private Optional<String> limits = Optional.of("services=2");

    private RestartWatch watch(final boolean followsLimits) {
        return new RestartWatch(() -> executable, () -> limits, "services=2", followsLimits);
    }

    // Harm: a first start with no kept line ends the planner as soon as it keeps porelod's first
    // line, though it already runs on those limits; a planner the window started stays gone.
    @Test
    void theFirstKeptLineEndsNothingWhenThePlannerAlreadyRunsOnIt() {
        limits = Optional.empty();
        final RestartWatch watch = watch(true);
        limits = Optional.of("services=2");

        assertThat(watch.check()).as("the line it runs on").isInstanceOf(Decision.Stay.class);
    }

    // Harm: a first start on the defaults that never takes the other limits porelod gave.
    @Test
    void theFirstKeptLineOtherThanTheRunningOneEndsThePlanner() {
        limits = Optional.empty();
        final RestartWatch watch = watch(true);
        limits = Optional.of("services=3");

        assertThat(watch.check()).as("other limits").isInstanceOf(Decision.Restart.class);
    }

    // Harm: a planner that keeps running an executable the package replaced.
    @Test
    void aReplacedExecutableEndsThePlannerOnceTheNewStampStands() {
        final RestartWatch watch = watch(true);
        assertThat(watch.check()).as("nothing changed").isInstanceOf(Decision.Stay.class);

        executable = Optional.of("size 12 time 2");
        assertThat(watch.check())
                .as("first sight of the new file")
                .isInstanceOf(Decision.Stay.class);
        assertThat(watch.check())
                .as("seen the same twice: it is whole")
                .isInstanceOf(Decision.Restart.class);
    }

    // Harm: a restart into a file still being written, or while the package swaps it.
    @Test
    void aFileStillChangingOrBrieflyGoneEndsNothing() {
        final RestartWatch watch = watch(true);
        executable = Optional.of("size 12 time 2");
        watch.check();
        executable = Optional.of("size 14 time 3");
        assertThat(watch.check()).as("still changing").isInstanceOf(Decision.Stay.class);
        executable = Optional.empty();
        assertThat(watch.check()).as("gone for a moment").isInstanceOf(Decision.Stay.class);
        executable = Optional.of("size 10 time 1");
        assertThat(watch.check()).as("back as it was").isInstanceOf(Decision.Stay.class);
    }

    // Harm: a changed limits line that never takes effect until somebody restarts by hand.
    @Test
    void aChangedKeptLimitsLineEndsAPlannerRunningOnItAtOnce() {
        final RestartWatch watch = watch(true);
        limits = Optional.of("services=3");

        assertThat(watch.check())
                .as("restart, with a reason")
                .isInstanceOfSatisfying(
                        Decision.Restart.class,
                        restart -> assertThat(restart.reason()).contains("limits"));
    }

    // Harm: a planner given its limits on the command line ending over a line it never uses.
    @Test
    void aChangedKeptLineEndsNothingForAPlannerNotRunningOnIt() {
        final RestartWatch watch = watch(false);
        limits = Optional.of("services=3");

        assertThat(watch.check()).isInstanceOf(Decision.Stay.class);
    }

    // Harm: a line that cannot be read for a moment ending the planner.
    @Test
    void aKeptLineThatCannotBeReadEndsNothing() {
        final RestartWatch watch = watch(true);
        limits = Optional.empty();

        assertThat(watch.check()).isInstanceOf(Decision.Stay.class);
    }

    // Harm: a restart code the unit would not restart on.
    @Test
    void theRestartCodeIsOneThatIsNeitherARefusalNorAnotherPlannerRunning() {
        assertThat(RestartWatch.EXIT_CODE).isNotIn(0, 64, 75, 143);
    }
}
