package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.fuin.porelo.wire.LimitFactors;
import org.junit.jupiter.api.Test;

/** Tests the pace one project's saves share toward GitHub. */
class WritePaceTest {

    private static final Instant NOW = Instant.parse("2026-11-20T12:00:00Z");

    @Test
    void aSaveWritesWhileAnotherSavesCallIsStillAtGitHub() throws Exception {
        // Harm: one save's slow call to GitHub holding every other save of the project, since
        // the shared pace would be held across the call instead of only its own bookkeeping.
        final WritePace pace =
                new WritePace(() -> NOW, wait -> {}, "a-token", LimitFactors.DEFAULT);
        final CountDownLatch atGitHub = new CountDownLatch(1);
        final CountDownLatch answer = new CountDownLatch(1);
        final ExecutorService saves = Executors.newFixedThreadPool(2);
        try {
            final Future<String> slow =
                    saves.submit(
                            () ->
                                    pace.again(
                                            "a slow write",
                                            () -> {
                                                atGitHub.countDown();
                                                try {
                                                    answer.await();
                                                } catch (final InterruptedException e) {
                                                    Thread.currentThread().interrupt();
                                                }
                                                return "slow";
                                            }));
            assertThat(atGitHub.await(10, TimeUnit.SECONDS))
                    .as("the first save's call reached GitHub")
                    .isTrue();

            final Future<String> other =
                    saves.submit(() -> pace.once("another write", () -> "other"));

            assertThat(other.get(10, TimeUnit.SECONDS))
                    .as("the other save's write, made while the first call is still at GitHub")
                    .isEqualTo("other");
            assertThat(slow.isDone()).as("the first call still at GitHub").isFalse();
            answer.countDown();
            assertThat(slow.get(10, TimeUnit.SECONDS))
                    .as("the first call's answer")
                    .isEqualTo("slow");
        } finally {
            answer.countDown();
            saves.shutdownNow();
        }
    }

    @Test
    void commentsStayAtMostEightyInAnyMinute() {
        // Harm: comments sent past GitHub's 80 a minute, which it refuses as sent too quickly.
        // The writes stand no spacing apart here, so only the comments' own window holds them.
        final Instant[] now = {NOW};
        final List<Instant> sent = new ArrayList<>();
        final WritePace pace =
                new WritePace(
                        () -> now[0],
                        wait -> now[0] = now[0].plus(wait),
                        "a-token",
                        LimitFactors.DEFAULT,
                        Duration.ZERO);

        for (int request = 0; request < 40; request++) {
            pace.comments(
                    "five comments",
                    5,
                    () -> {
                        for (int part = 0; part < 5; part++) {
                            sent.add(now[0]);
                        }
                        return null;
                    });
        }

        for (final Instant end : sent) {
            assertThat(
                            sent.stream()
                                    .filter(
                                            at ->
                                                    at.isAfter(end.minus(WritePace.COMMENT_WINDOW))
                                                            && !at.isAfter(end)))
                    .as("the comments in the minute up to " + end)
                    .hasSizeLessThanOrEqualTo(WritePace.COMMENTS);
        }
    }

    @Test
    void commentsRefusedAsSentTooQuicklyWaitAWholeWindowFromTheRefusal() {
        // Harm: comments GitHub refused as sent too quickly sent again before a whole minute
        // passed, refused again, since GitHub counts comments of the token the pace never saw.
        final Instant[] now = {NOW};
        final List<Instant> sent = new ArrayList<>();
        final WritePace pace =
                new WritePace(
                        () -> now[0],
                        wait -> now[0] = now[0].plus(wait),
                        "a-token",
                        LimitFactors.DEFAULT);
        pace.comments("five comments", 5, () -> sent.add(now[0]));

        now[0] = NOW.plus(Duration.ofSeconds(10));

        assertThat(pace.holdComments()).as("the pace holds for the window").isTrue();
        pace.comments("three comments again", 3, () -> sent.add(now[0]));

        assertThat(sent)
                .as("the comments, then the three a whole minute after the refusal")
                .containsExactly(NOW, NOW.plus(Duration.ofSeconds(70)));
    }

    @Test
    void aRequestThatMakesLinksTakesATurnForEach() {
        // Harm: eight links made at once count as one write, so GitHub refuses what creates
        // content as sent too quickly.
        final Instant[] now = {NOW};
        final WritePace pace =
                new WritePace(
                        () -> now[0],
                        wait -> now[0] = now[0].plus(wait),
                        "a-token",
                        LimitFactors.DEFAULT);

        pace.links("eight links", 8, () -> now[0]);

        assertThat(now[0])
                .as("the three links past the burst")
                .isEqualTo(NOW.plus(WritePace.SPACING.multipliedBy(8 - WritePace.BURST)));
    }

    @Test
    void aRequestThatOnlyRemovesLinksTakesOneTurn() {
        // Harm: removed links slow a save though GitHub does not count them, or take no turn.
        final Instant[] now = {NOW};
        final WritePace pace =
                new WritePace(
                        () -> now[0],
                        wait -> now[0] = now[0].plus(wait),
                        "a-token",
                        LimitFactors.DEFAULT);

        for (int request = 0; request <= WritePace.BURST; request++) {
            pace.links("links removed", 0, () -> now[0]);
        }

        assertThat(now[0]).as("the one past the burst").isEqualTo(NOW.plus(WritePace.SPACING));
    }
}
