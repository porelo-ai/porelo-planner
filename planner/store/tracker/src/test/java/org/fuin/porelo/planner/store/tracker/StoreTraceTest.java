package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.planner.store.Traces;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the store tells whoever traces it of its polls, its whole reads and the adapter's calls. */
class StoreTraceTest {

    private final List<String> told = new CopyOnWriteArrayList<>();

    /** Each step begun: its place, its name, and the place it began under or that it is alone. */
    private final List<String> begun = new CopyOnWriteArrayList<>();

    /** The places linked as waited for. */
    private final List<Object> waited = new CopyOnWriteArrayList<>();

    private final AtomicInteger steps = new AtomicInteger();

    private final ThreadLocal<Deque<String>> under = ThreadLocal.withInitial(ArrayDeque::new);

    private final Traces.Tracer tracer =
            new Traces.Tracer() {
                @Override
                public Traces.Step begin(
                        final Traces.Kind kind, final String name, final boolean alone) {
                    final String place = kind + "#" + steps.incrementAndGet();
                    begun.add(
                            place
                                    + " "
                                    + name
                                    + (alone ? " alone" : " under " + under.get().peek()));
                    under.get().push(place);
                    return new Traces.Step() {
                        @Override
                        public void says(final Traces.Fact fact, final String value) {
                            told.add(kind + " " + fact + "=" + value);
                        }

                        @Override
                        public void says(final Traces.Fact fact, final long value) {
                            told.add(kind + " " + fact + "=" + value);
                        }

                        @Override
                        public void failed(final String name) {
                            told.add(kind + " failed " + name);
                        }

                        @Override
                        public void linked(final @Nullable Object place) {}

                        @Override
                        public void close() {
                            under.get().pop();
                        }
                    };
                }

                @Override
                public void took(final String name, final long nanos) {}

                @Override
                public @Nullable Object here() {
                    return under.get().peek();
                }

                @Override
                public Object waiting() {
                    return Thread.currentThread();
                }

                @Override
                public void waits(final Object waiting, final Object place) {
                    waited.add(place);
                }

                @Override
                public Runnable carrying(final Runnable task) {
                    return task;
                }

                @Override
                public Map<String, String> environment() {
                    return Map.of();
                }
            };

    @BeforeEach
    void trace() {
        Traces.tracedBy(tracer);
    }

    @AfterEach
    void untrace() {
        Traces.untraced(tracer);
    }

    @Test
    void aPollTellsWhetherItReadTheBoardWholeAnsweredTheOneHeldOrLaidAChangeOnIt() {
        // Harm: nobody sees that every poll reads the board whole, which spends the rate limit.
        final TrackerBoards boards = new TrackerBoards();
        final TrackerStore store = (TrackerStore) boards.store();

        Traces.poll(store::poll);
        assertThat(told)
                .as("the first poll")
                .contains("POLL BRANCH=whole", "WHOLE_READ REPOSITORY=example-project")
                .anyMatch(line -> line.startsWith("WHOLE_READ REASON="));
        told.clear();

        Traces.poll(store::poll);
        assertThat(told)
                .as("a poll of an unchanged board")
                .contains("POLL BRANCH=served", "ADAPTER VIEW=ChangedSince")
                .noneMatch(line -> line.startsWith("WHOLE_READ"));
        told.clear();

        boards.memory.asPerson(boards.issue, entry -> entry.column = "Backlog");
        Traces.poll(store::poll);
        assertThat(told)
                .as("a poll of a board with one item moved")
                .contains("POLL BRANCH=look", "POLL ITEMS=1")
                .noneMatch(line -> line.startsWith("WHOLE_READ"));
    }

    @Test
    void anAdaptersFailureIsToldByItsNameAndItsWait() {
        // Harm: a tracker that asks to wait looks like one that is down; or its words leave.
        final TrackerException limited =
                new TrackerException(
                        new Failure.RateLimited(Duration.ofSeconds(90), "MARK of the tracker"));
        assertThatThrownBy(
                        () ->
                                AdapterCalls.read(
                                        "issues",
                                        "github.com",
                                        () -> {
                                            throw limited;
                                        }))
                .isSameAs(limited);
        assertThat(told)
                .containsExactly(
                        "ADAPTER SERVICE=issues",
                        "ADAPTER METHOD=read",
                        "ADAPTER VIEW=issues",
                        "ADAPTER HOST=github.com",
                        "ADAPTER RETRY_AFTER=90",
                        "ADAPTER failed RateLimited",
                        "ADAPTER failed TrackerException");
    }

    @Test
    void aWriteTheTrackerDidNotTakeIsToldAsFailed() {
        // Harm: a save that wrote nothing reads as one that went well.
        final BatchId id = new BatchId("b1");
        AdapterCalls.execute(
                null,
                List.of(
                        new Batch(
                                id,
                                List.of(
                                        new Command.AddComment(
                                                new CommandId("c1"), new IssueRef("i1"), "MARK")))),
                () ->
                        List.<BatchResult>of(
                                new BatchResult.NotWritten(
                                        id,
                                        new CommandId("c1"),
                                        new Failure.Unreachable("MARK of the tracker"))));
        assertThat(told).contains("ADAPTER COMMANDS=1", "ADAPTER failed Unreachable");
        assertThat(told).noneMatch(line -> line.contains("MARK"));
    }

    /** The place of the step begun last under a name. */
    private String place(final String name) {
        return begun.stream()
                .filter(step -> step.contains(" " + name + " "))
                .reduce((first, last) -> last)
                .map(step -> step.substring(0, step.indexOf(' ')))
                .orElse("none");
    }

    private static TrackerStore store(
            final BoardReader reader, final Supplier<ProjectConfig> files, final AtomicLong nanos) {
        return new TrackerStore(
                TrackerBoards.config(),
                files,
                new TrackerStore.Parts(
                        reader,
                        ChangeProbe.ALWAYS_CHANGED,
                        AccessRefusals.DEFAULT,
                        states -> null,
                        RepositoryLabels.NONE,
                        nanos::get,
                        new BoardTurns(),
                        Duration.ofSeconds(5)),
                origin -> "invented-token-0123456789",
                Duration.ofSeconds(5));
    }

    @Test
    void theFirstBoardsReadAndTheLookAfterItAreEachATraceOfTheirOwn() {
        // Harm: what the store does on threads of its own hangs in no trace, or in that of whoever
        // came by first.
        final Snapshot read = new TrackerBoards().reader().read(TrackerBoards.config());
        steps.set(0);
        begun.clear();

        store(config -> read, TrackerBoards::config, new AtomicLong()).board();

        final var softly = new org.assertj.core.api.SoftAssertions();
        softly.assertThat(begun)
                .as("the first board's read")
                .anyMatch(step -> step.endsWith(" planner.first_board alone"))
                .anyMatch(
                        step ->
                                step.endsWith(
                                        " planner.whole_read under "
                                                + place("planner.first_board")));
        softly.assertThat(begun)
                .as("the look after it")
                .anyMatch(step -> step.endsWith(" planner.look alone"));
        softly.assertAll();
    }

    @Test
    void whoWaitsForTheFirstBoardIsLinkedToItsReadAndNeverToOneBefore() {
        // Harm: a call that failed at once is shown waiting for a read of an hour ago.
        final AtomicBoolean unread = new AtomicBoolean();
        final AtomicLong nanos = new AtomicLong();
        final TrackerStore store =
                store(
                        config -> {
                            throw new TrackerException(new Failure.Unreachable("down"));
                        },
                        () -> {
                            if (unread.get()) {
                                throw new IllegalStateException("the files are not read");
                            }
                            return TrackerBoards.config();
                        },
                        nanos);
        assertThatThrownBy(store::board).as("the read that failed").isNotNull();
        final String first = place("planner.first_board");
        final String whole = place("planner.whole_read");
        assertThat(waited).as("the first caller").hasSize(1);
        waited.clear();
        unread.set(true);
        nanos.addAndGet(Duration.ofHours(1).toNanos());

        assertThatThrownBy(store::board).as("one that ended before it read").isNotNull();

        assertThat(place("planner.whole_read")).as("no second whole read").isEqualTo(whole);
        assertThat(waited).as("the second caller").hasSize(1).doesNotContain(first, whole);
        assertThat(waited).as("the read of its own").containsExactly(place("planner.first_board"));
    }

    @Test
    void aRefusalNobodyWaitedForLinksNobodyWhoIsToldIt() throws Exception {
        // Harm: a call answered at once is shown waiting for a read that had ended before it.
        final CountDownLatch release = new CountDownLatch(1);
        final CompletableFuture<Thread> reads = new CompletableFuture<>();
        final TrackerStore store =
                store(
                        config -> {
                            reads.complete(Thread.currentThread());
                            try {
                                release.await(30, TimeUnit.SECONDS);
                            } catch (final InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                            }
                            throw new TrackerException(new Failure.Unreachable("down"));
                        },
                        TrackerBoards::config,
                        new AtomicLong());
        final Thread gone =
                Thread.ofPlatform()
                        .start(
                                () -> {
                                    Thread.currentThread().interrupt();
                                    assertThatThrownBy(store::board).isNotNull();
                                });
        gone.join();
        release.countDown();
        reads.get(10, TimeUnit.SECONDS).join();
        waited.clear();

        assertThatThrownBy(store::board).as("the refusal told once").isNotNull();

        assertThat(waited).as("what the one told it waited for").isEmpty();
    }

    @Test
    void whoJoinsAWholeReadUnderWayIsLinkedToIt() throws Exception {
        // Harm: a call that waited for another's read shows nothing of what it waited for.
        final Snapshot read = new TrackerBoards().reader().read(TrackerBoards.config());
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final TrackerStore store =
                store(
                        config -> {
                            inside.countDown();
                            try {
                                release.await(30, TimeUnit.SECONDS);
                            } catch (final InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                            }
                            return read;
                        },
                        TrackerBoards::config,
                        new AtomicLong());
        final Thread leads = Thread.ofPlatform().start(store::refresh);
        assertThat(inside.await(10, TimeUnit.SECONDS)).as("the read runs").isTrue();
        final Thread joins = Thread.ofPlatform().start(store::refresh);
        for (int tries = 0; joins.getState() != Thread.State.WAITING && tries < 1000; tries++) {
            Thread.sleep(10);
        }
        final String whole = place("planner.whole_read");
        release.countDown();
        leads.join();
        joins.join();

        assertThat(waited).as("the one that joined").containsExactly(whole);
    }
}
