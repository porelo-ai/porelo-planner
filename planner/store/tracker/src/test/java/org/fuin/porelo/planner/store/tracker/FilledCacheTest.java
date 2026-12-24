package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.fuin.porelo.issues.api.Failure;
import org.fuin.porelo.issues.api.IssueTracker;
import org.fuin.porelo.issues.api.Progress;
import org.fuin.porelo.issues.api.TrackerException;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command.MoveTo;
import org.fuin.porelo.issues.api.command.CommandResult;
import org.fuin.porelo.issues.api.model.BatchId;
import org.fuin.porelo.issues.api.model.CommandId;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.issues.api.view.View;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** How the planner asks an adapter whose cache is empty. */
class FilledCacheTest {

    /** An adapter whose cache is empty until a whole board fills it, telling each call. */
    private static final class EmptyAtFirst implements IssueTracker {

        final List<String> calls = new CopyOnWriteArrayList<>();

        /** The batches sent in each call of execute, by id. */
        final List<List<String>> sent = new CopyOnWriteArrayList<>();

        /** How many calls were answered notLoaded. */
        final AtomicInteger notLoaded = new AtomicInteger();

        volatile boolean filled;

        /** Whether a whole board leaves the cache empty. */
        volatile boolean neverFills;

        /** The batches answered notLoaded while the cache is empty; null for every batch. */
        volatile @Nullable Set<String> unloaded;

        /** How a whole board fails, or null when it is answered. */
        volatile @Nullable Failure wholeFails;

        /** How the call of execute after the first fails, or null when it is answered. */
        volatile @Nullable Failure resendFails;

        /** What a whole board waits for before it is answered. */
        volatile CountDownLatch wholeWaits = new CountDownLatch(0);

        @Override
        public <R> R read(final View<R> view, final Progress progress) {
            calls.add(view.getClass().getSimpleName());
            if (view instanceof View.WholeBoard || view instanceof View.Reload) {
                final Failure fails = wholeFails;
                if (fails != null) {
                    throw new TrackerException(fails);
                }
                try {
                    wholeWaits.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                filled = !neverFills;
                return null;
            }
            if (!filled) {
                notLoaded.incrementAndGet();
                throw new TrackerException(new Failure.NotLoaded("no cache held"));
            }
            return null;
        }

        @Override
        public List<BatchResult> execute(final List<Batch> batches, final Duration within) {
            calls.add("Execute");
            sent.add(batches.stream().map(batch -> batch.id().value()).toList());
            final Failure fails = resendFails;
            if (fails != null && sent.size() > 1) {
                throw new TrackerException(fails);
            }
            final Set<String> ids = unloaded;
            final List<BatchResult> answer =
                    batches.stream()
                            .<BatchResult>map(
                                    batch ->
                                            !filled
                                                            && (ids == null
                                                                    || ids.contains(
                                                                            batch.id().value()))
                                                    ? new BatchResult.NotWritten(
                                                            batch.id(),
                                                            null,
                                                            new Failure.NotLoaded("no cache held"))
                                                    : written(batch))
                            .toList();
            if (answer.stream().anyMatch(BatchResult.NotWritten.class::isInstance)) {
                notLoaded.incrementAndGet();
            }
            return answer;
        }
    }

    private static BatchResult written(final Batch batch) {
        return new BatchResult.Written(
                batch.id(),
                batch.commands().stream()
                        .<CommandResult>map(command -> new CommandResult.Done(command.id()))
                        .toList(),
                Map.of(),
                Map.of(),
                List.of());
    }

    private static Batch batch(final String id) {
        return new Batch(
                new BatchId(id),
                List.of(
                        new MoveTo(
                                new CommandId(id + "/move"),
                                new IssueRef("example-project#1"),
                                "Doing")));
    }

    private static Failure failure(final Throwable e) {
        return ((TrackerException) e).failure();
    }

    @Test
    void aViewOnAnEmptyCacheFillsItWithTheWholeBoardAndIsAskedOnceAgain() {
        // Harm: the planner takes notLoaded as the tracker's failure and shows no board, or
        // asks the adapter again and again without filling its cache.
        final EmptyAtFirst adapter = new EmptyAtFirst();

        new FilledCache(adapter).read(new View.BoardSchema());

        assertThat(adapter.calls)
                .as("the calls the adapter saw")
                .containsExactly("BoardSchema", "WholeBoard", "BoardSchema");
    }

    @Test
    void aSecondNotLoadedRightAfterTheFillIsRefusedAndNotAskedAThirdTime() {
        // Harm: a broken adapter keeps the planner in a loop of whole reads.
        final EmptyAtFirst adapter = new EmptyAtFirst();
        adapter.neverFills = true;

        assertThatThrownBy(() -> new FilledCache(adapter).read(new View.BoardSchema()))
                .isInstanceOf(TrackerException.class)
                .satisfies(e -> assertThat(failure(e)).isInstanceOf(Failure.Internal.class));
        assertThat(adapter.calls).hasSize(3);
    }

    @Test
    void aWholeBoardOrReloadAnsweredNotLoadedIsToldAsItIsWithoutAFill() {
        // Harm: a whole read the adapter cannot answer is followed by another whole read, which
        // can only fail the same way, doubling the wait before the person is told.
        for (final View<?> whole : List.of(new View.WholeBoard(), new View.Reload())) {
            final EmptyAtFirst adapter = new EmptyAtFirst();
            adapter.wholeFails = new Failure.NotLoaded("no cache held");

            assertThatThrownBy(() -> new FilledCache(adapter).read(whole))
                    .as(whole.getClass().getSimpleName())
                    .isInstanceOf(TrackerException.class)
                    .satisfies(e -> assertThat(failure(e)).isInstanceOf(Failure.NotLoaded.class));
            assertThat(adapter.calls)
                    .as("the calls for " + whole.getClass().getSimpleName())
                    .containsExactly(whole.getClass().getSimpleName());
        }
    }

    @Test
    void aFillAnsweredNotLoadedIsRefusedAsTheAdaptersFault() {
        // Harm: the fill's own notLoaded reaches the store as an empty cache, which tells the
        // person the tracker is unreachable while the adapter is at fault.
        final EmptyAtFirst adapter = new EmptyAtFirst();
        adapter.wholeFails = new Failure.NotLoaded("no cache held");

        assertThatThrownBy(() -> new FilledCache(adapter).read(new View.BoardSchema()))
                .isInstanceOf(TrackerException.class)
                .satisfies(
                        e -> {
                            assertThat(failure(e)).isInstanceOf(Failure.Internal.class);
                            assertThat(failure(e).message()).contains("notLoaded");
                        });
        assertThat(adapter.calls).containsExactly("BoardSchema", "WholeBoard");
    }

    @Test
    void aFillThatFailsOtherwiseIsToldWithItsOwnFailure() {
        // Harm: a rate limit or a refused login of the fill is told as the adapter's fault, so
        // the planner neither waits the limit out nor asks for the login again.
        final EmptyAtFirst adapter = new EmptyAtFirst();
        final Failure limit = new Failure.RateLimited(Duration.ofMinutes(1), "limit");
        adapter.wholeFails = limit;

        assertThatThrownBy(() -> new FilledCache(adapter).read(new View.BoardSchema()))
                .isInstanceOf(TrackerException.class)
                .satisfies(e -> assertThat(failure(e)).isEqualTo(limit));
        assertThat(adapter.calls).containsExactly("BoardSchema", "WholeBoard");
    }

    @Test
    void aBatchAnsweredNotLoadedIsResentAloneAfterTheFillAndTheOthersAnswersStand() {
        // Harm: a save whose batch met an empty cache is told failed though nothing of it was
        // written, or the batches written already are sent a second time.
        final EmptyAtFirst adapter = new EmptyAtFirst();
        adapter.unloaded = Set.of("b");

        final List<BatchResult> answer =
                new FilledCache(adapter)
                        .execute(
                                List.of(batch("a"), batch("b"), batch("c")),
                                TrackerLimits.WRITE_WITHIN);

        assertThat(adapter.calls).containsExactly("Execute", "WholeBoard", "Execute");
        assertThat(adapter.sent)
                .as("the batches of each call")
                .containsExactly(List.of("a", "b", "c"), List.of("b"));
        assertThat(answer)
                .as("one written answer per batch, in the order sent")
                .allSatisfy(result -> assertThat(result).isInstanceOf(BatchResult.Written.class))
                .extracting(result -> ((BatchResult.Written) result).batch().value())
                .containsExactly("a", "b", "c");
    }

    @Test
    void anExecuteAnsweredNotLoadedAgainAfterTheFillIsRefused() {
        // Harm: a broken adapter keeps a save in a loop of whole reads, or its batches are told
        // not sent and sent again unseen.
        final EmptyAtFirst adapter = new EmptyAtFirst();
        adapter.neverFills = true;

        assertThatThrownBy(
                        () ->
                                new FilledCache(adapter)
                                        .execute(List.of(batch("a")), TrackerLimits.WRITE_WITHIN))
                .isInstanceOf(TrackerException.class)
                .satisfies(e -> assertThat(failure(e)).isInstanceOf(Failure.Internal.class));
        assertThat(adapter.calls).containsExactly("Execute", "WholeBoard", "Execute");
    }

    @Test
    void aBatchNotLoadedAgainBesideOneWrittenIsRefusedAloneAndTheWrittenOneStands() {
        // Harm: the refusal of the resent batch throws the written batch's answer away, so it is
        // told not sent and a create in it is made a second time.
        final EmptyAtFirst adapter = new EmptyAtFirst();
        adapter.neverFills = true;
        adapter.unloaded = Set.of("b");

        final List<BatchResult> answer =
                new FilledCache(adapter)
                        .execute(List.of(batch("a"), batch("b")), TrackerLimits.WRITE_WITHIN);

        assertThat(answer.get(0)).as("the batch written").isInstanceOf(BatchResult.Written.class);
        assertThat(answer.get(1))
                .as("the batch notLoaded again")
                .isInstanceOfSatisfying(
                        BatchResult.NotWritten.class,
                        not -> assertThat(not.why()).isInstanceOf(Failure.Internal.class));
        assertThat(adapter.calls).containsExactly("Execute", "WholeBoard", "Execute");
    }

    @Test
    void aFillThatFailsBesideAWrittenBatchLeavesTheWrittenAnswerAndTellsTheOtherNotWritten() {
        // Harm: a rate limit of the fill is thrown for the whole call, which tells the written
        // batch not sent, so a create in it is made a second time.
        final EmptyAtFirst adapter = new EmptyAtFirst();
        adapter.unloaded = Set.of("b");
        final Failure limit = new Failure.RateLimited(Duration.ofMinutes(1), "limit");
        adapter.wholeFails = limit;

        final List<BatchResult> answer =
                new FilledCache(adapter)
                        .execute(List.of(batch("a"), batch("b")), TrackerLimits.WRITE_WITHIN);

        assertThat(answer.get(0)).as("the batch written").isInstanceOf(BatchResult.Written.class);
        assertThat(answer.get(1))
                .as("the batch left unsent")
                .isInstanceOfSatisfying(
                        BatchResult.NotWritten.class,
                        not -> assertThat(not.why()).isEqualTo(limit));
    }

    @Test
    void aResendThatBreaksBesideAWrittenBatchTellsTheResentBatchUnknown() {
        // Harm: a resend that broke after it may have been sent is thrown for the whole call, or
        // told not sent, so the resent batch's create is made a second time.
        final EmptyAtFirst adapter = new EmptyAtFirst();
        adapter.unloaded = Set.of("b");
        adapter.resendFails = new Failure.Unreachable("broke");

        final List<BatchResult> answer =
                new FilledCache(adapter)
                        .execute(List.of(batch("a"), batch("b")), TrackerLimits.WRITE_WITHIN);

        assertThat(answer.get(0)).as("the batch written").isInstanceOf(BatchResult.Written.class);
        assertThat(answer.get(1))
                .as("the resent batch")
                .isInstanceOfSatisfying(
                        BatchResult.Written.class,
                        written ->
                                assertThat(written.commands())
                                        .singleElement()
                                        .isInstanceOf(CommandResult.Unknown.class));
    }

    @Test
    void callsThatMeetAnEmptyCacheTogetherWaitForOneFill() throws Exception {
        // Harm: a poll, a save and another read that meet the empty cache together each read the
        // whole board, minutes each on a large project.
        final EmptyAtFirst adapter = new EmptyAtFirst();
        final CountDownLatch release = new CountDownLatch(1);
        adapter.wholeWaits = release;
        final FilledCache cache = new FilledCache(adapter);
        final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

        final CompletableFuture<?> read =
                CompletableFuture.supplyAsync(() -> cache.read(new View.BoardSchema()), threads);
        awaitCalls(adapter.calls, "WholeBoard", 1);
        final CompletableFuture<List<BatchResult>> save =
                CompletableFuture.supplyAsync(
                        () -> cache.execute(List.of(batch("a")), TrackerLimits.WRITE_WITHIN),
                        threads);
        final CompletableFuture<?> other =
                CompletableFuture.supplyAsync(() -> cache.read(new View.Unlisted()), threads);
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (adapter.notLoaded.get() < 3 && System.nanoTime() < until) {
            Thread.onSpinWait();
        }
        assertThat(adapter.notLoaded.get())
                .as("the calls that met the empty cache while the fill ran")
                .isEqualTo(3);
        release.countDown();

        read.get(10, TimeUnit.SECONDS);
        assertThat(save.get(10, TimeUnit.SECONDS))
                .singleElement()
                .isInstanceOf(BatchResult.Written.class);
        other.get(10, TimeUnit.SECONDS);
        threads.close();
        assertThat(adapter.calls.stream().filter("WholeBoard"::equals))
                .as("whole reads")
                .hasSize(1);
    }

    private static void awaitCalls(final List<String> calls, final String call, final int count) {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (calls.stream().filter(call::equals).count() < count && System.nanoTime() < until) {
            Thread.onSpinWait();
        }
        assertThat(calls.stream().filter(call::equals)).as(call).hasSize(count);
    }
}
