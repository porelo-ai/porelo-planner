package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.Scope;
import org.junit.jupiter.api.Test;

/** The count of the plans' changes, and the work record's word of a plan's event written. */
class PlanChangesTest {

    private static final String REPOSITORY = "https://example.org/p/one.git";

    @Test
    void aChangeToldWakesAWaitAndTheNumberGrows() throws Exception {
        // Harm: a stream sleeps through a plan's change, or tells the same number twice.
        final PlanChanges changes = new PlanChanges();
        final long seen = changes.number();
        final Thread teller =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    sleep(50);
                                    changes.told();
                                });
        final long now = changes.await(seen, Duration.ofSeconds(10));
        teller.join();
        assertThat(now).as("the number after the change").isGreaterThan(seen);
        assertThat(changes.await(now, Duration.ofMillis(20))).as("nothing new").isEqualTo(now);
    }

    @Test
    void aWaitOfAnyLengthEndsWithTheChange() throws Exception {
        // Harm: a keep-alive set far ahead makes every stream fail as it starts to wait.
        final PlanChanges changes = new PlanChanges();
        final long seen = changes.number();
        final Thread teller =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    sleep(50);
                                    changes.told();
                                });
        final long now = changes.await(seen, Duration.ofDays(365L * 1_000_000));
        teller.join();
        assertThat(now).as("the change ends the longest wait").isEqualTo(seen + 1);
    }

    @Test
    void theStopEndsEveryWait() throws Exception {
        // Harm: the planner's stop waits for a window's stream that never ends.
        final PlanChanges changes = new PlanChanges();
        final Thread closer =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    sleep(50);
                                    changes.close();
                                });
        final long before = System.nanoTime();
        changes.await(changes.number(), Duration.ofSeconds(10));
        closer.join();
        assertThat(changes.closed()).as("closed").isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - before))
                .as("the wait ended with the stop")
                .isLessThan(Duration.ofSeconds(5));
    }

    @Test
    void theRecordTellsAPlansEventAfterItsWriteOutsideItsLocks() throws Exception {
        // Harm: the listener runs under the record's lock, so a slow stream holds up every save,
        // or it is told before the event stands.
        try (WorkRecord records = new WorkRecord(Map.of(), true)) {
            final List<Boolean> heldWhenTold = new ArrayList<>();
            records.onPlanWritten(project -> heldWhenTold.add(records.held(project)));
            final var record = records.open("one", REPOSITORY, null);
            final PlanFileCodec codec = new PlanFileCodec();
            final PlanEvent drafted = drafted("draft-a");

            record.commitPlan(
                    drafted.subject(), revision -> codec.line(drafted.withRevision(revision)));
            assertThat(heldWhenTold).as("told once, after the commit").containsExactly(false);

            final PlanEvent other = drafted("draft-b");
            record.locked(
                    session -> {
                        record.commitPlan(
                                other.subject(),
                                revision -> codec.line(other.withRevision(revision)));
                        assertThat(heldWhenTold).as("not told within the lock").hasSize(1);
                        return null;
                    });
            assertThat(heldWhenTold)
                    .as("told once the lock is let go")
                    .containsExactly(false, false);

            record.locked(session -> null);
            assertThat(heldWhenTold).as("nothing told without a plan's event").hasSize(2);
        }
    }

    @Test
    void aListenerThatFailsIsLoggedAndThePlansEventStands() throws Exception {
        // Harm: a stream's fault undoes a plan's write, or fails the person's call that made it.
        final ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        final Logger log = (Logger) org.slf4j.LoggerFactory.getLogger(WorkRecord.class);
        log.addAppender(lines);
        try (WorkRecord records = new WorkRecord(Map.of(), true)) {
            records.onPlanWritten(
                    project -> {
                        throw new IllegalStateException("echo marker");
                    });
            final var record = records.open("one", REPOSITORY, null);
            final PlanFileCodec codec = new PlanFileCodec();
            final PlanEvent drafted = drafted("draft-a");

            record.commitPlan(
                    drafted.subject(), revision -> codec.line(drafted.withRevision(revision)));

            assertThat(record.planIds()).as("the plan's event stands").contains("draft-a");
        } finally {
            log.detachAppender(lines);
        }
        assertThat(lines.list)
                .filteredOn(line -> line.getFormattedMessage().contains("echo marker"))
                .as("the listener's fault is logged once")
                .hasSize(1);
    }

    private static PlanEvent drafted(final String id) {
        return PlanDrafts.drafted(
                id,
                new Scope(List.of(new Scope.Entry("AA1", "ST1"))),
                PlanRules.DEFAULT,
                Maker.PERSON,
                null,
                Instant.now());
    }

    private static void sleep(final long millis) {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
