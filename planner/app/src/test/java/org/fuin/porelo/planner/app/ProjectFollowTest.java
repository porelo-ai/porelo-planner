package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.fuin.porelo.planner.core.TaskRecords;
import org.fuin.porelo.planner.core.porelo.PoreloProjects;
import org.fuin.porelo.planner.core.porelo.ProjectRule;
import org.junit.jupiter.api.Test;

/** How the follow of Porelo's list ends and tries again. */
class ProjectFollowTest {

    private static final PoreloProjects.PoreloProject A =
            new PoreloProjects.PoreloProject(
                    "a", new PoreloProjects.Host.None(), true, "https://x/a");

    private final AtomicInteger planned = new AtomicInteger();

    private final ProjectRule rule =
            new ProjectRule(
                    new ProjectRule.Plans() {
                        @Override
                        public void plan(
                                final String name,
                                final String repository,
                                final boolean hostedHere) {
                            planned.incrementAndGet();
                        }

                        @Override
                        public void hosted(final String name, final boolean hostedHere) {}

                        @Override
                        public void drop(final String name) {}
                    });

    /** A porelo whose watch hands a list after the latch, as a stream that outlives the close. */
    private static final class Late implements PoreloProjects {
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch handed = new CountDownLatch(1);

        @Override
        public List<PoreloProject> list() {
            throw new TaskRecords.Unanswered("not used");
        }

        @Override
        public void watch(final Predicate<List<PoreloProject>> taker) {
            inside.countDown();
            boolean waiting = true;
            while (waiting) {
                try {
                    if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new IllegalStateException("release was not counted down within 30 s");
                    }
                    waiting = false;
                } catch (final InterruptedException e) {
                    // The close's interrupt is not the end of this stream.
                }
            }
            taker.test(List.of(A));
            handed.countDown();
        }
    }

    @Test
    void aListThatArrivesAfterTheCloseIsNotGivenToTheRule() throws Exception {
        // Harm: a list taken while the planner shuts down opens a project whose store the closing
        // registry never retires.
        final Late porelo = new Late();
        final ProjectFollow follow =
                new ProjectFollow(porelo, rule, Duration.ofMillis(20), Duration.ofMillis(100));
        follow.start();
        assertThat(porelo.inside.await(10, TimeUnit.SECONDS)).as("the watch began").isTrue();

        follow.close();
        porelo.release.countDown();
        assertThat(porelo.handed.await(10, TimeUnit.SECONDS)).as("the list was handed").isTrue();

        assertThat(planned.get()).as("projects planned from a list after the close").isZero();
        assertThat(rule.standings()).as("the rule's standings").isEmpty();
    }
}
