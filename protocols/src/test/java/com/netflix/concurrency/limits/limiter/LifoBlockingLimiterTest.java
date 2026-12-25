package com.netflix.concurrency.limits.limiter;

import com.netflix.concurrency.limits.Limiter;
import com.netflix.concurrency.limits.limit.SettableLimit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

public class LifoBlockingLimiterTest {

    private final Executor                     executor = Executors.newVirtualThreadPerTaskExecutor();
    private       LifoBlockingLimiter<Integer> blockingLimiter;
    private       SettableLimit                limit;
    private       SimpleLimiter<Integer>       simpleLimiter;

    @Test
    public void adaptWhenLimitDecreases() {
        List<Optional<Limiter.Listener>> listeners = acquireN(blockingLimiter, 4);

        limit.setLimit(3);

        listeners.get(0).get().onSuccess();

        // Next acquire will reject and block
        long start = System.nanoTime();
        Optional<Limiter.Listener> listener = blockingLimiter.acquire(null);
        long duration = TimeUnit.SECONDS.toMillis(System.nanoTime() - start);
        assertTrue(duration >= 1, "Duration = " + duration);
        assertFalse(listener.isPresent());
    }

    @Test
    public void adaptWhenLimitIncreases() {
        acquireN(blockingLimiter, 4);

        limit.setLimit(5);

        // Next acquire will succeed with no delay
        long start = System.nanoTime();
        Optional<Limiter.Listener> listener = blockingLimiter.acquire(null);
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(duration < 100, "Duration = " + duration);
        assertTrue(listener.isPresent());
    }

    @BeforeEach
    public void before() {
        limit = SettableLimit.startingAt(4);
        simpleLimiter = SimpleLimiter.newBuilder().limit(limit).build();
        blockingLimiter = LifoBlockingLimiter.newBuilder(simpleLimiter)
                                             .backlogSize(10)
                                             .backlogTimeout(1, TimeUnit.SECONDS)
                                             .build();
    }

    @Test
    public void blockWhenFullAndTimeout() {
        // Acquire all 4 available tokens
        for (int i = 0; i < 4; i++) {
            Optional<Limiter.Listener> listener = blockingLimiter.acquire(null);
            assertTrue(listener.isPresent());
        }

        // Next acquire will block for 1 second
        long start = System.nanoTime();
        Optional<Limiter.Listener> listener = blockingLimiter.acquire(null);
        long duration = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
        assertTrue(duration >= 1);
        assertFalse(listener.isPresent());
    }

    /** The wait is over while another caller is passing its permit on */
    @Test
    public void aPermitReleasedAtTheTimeoutIsNotLost() throws Exception {
        permitIsNotLost(50, _ -> {
        });
    }

    @Test
    public void aPermitReleasedAtAnInterruptIsNotLost() throws Exception {
        permitIsNotLost(60_000, Thread::interrupt);
    }

    /** The last permit is released after a caller has been refused it, and before that caller waits */
    @Test
    public void aPermitReleasedBeforeTheWaitIsTaken() {
        var one = SimpleLimiter.<Integer>newBuilder().limit(SettableLimit.startingAt(1)).build();
        var held = new AtomicReference<Limiter.Listener>();
        Limiter<Integer> refusing = context -> {
            var acquired = one.acquire(context);
            var last = held.getAndSet(null);
            if (acquired.isEmpty() && last != null) {
                last.onSuccess();
            }
            return acquired;
        };
        var limiter = LifoBlockingLimiter.newBuilder(refusing).backlogTimeoutMillis(200).build();
        var first = limiter.acquire(1).orElseThrow();
        held.set(first);
        assertTrue(limiter.acquire(2).isPresent());
    }

    private void permitIsNotLost(long timeoutMillis, Consumer<Thread> end) throws Exception {
        var one = SimpleLimiter.<Integer>newBuilder().limit(SettableLimit.startingAt(1)).build();
        var waiter = new AtomicReference<Thread>();
        // called by the one that releases, with the lock held: go on when the waiter has given up, and wants the lock
        Limiter<Integer> slow = context -> {
            var waiting = waiter.get();
            if (waiting != null && waiting != Thread.currentThread()) {
                end.accept(waiting);
                while (waiting.getState() != Thread.State.BLOCKED) {
                    Thread.onSpinWait();
                }
            }
            return one.acquire(context);
        };
        var limiter = LifoBlockingLimiter.newBuilder(slow).backlogTimeoutMillis(timeoutMillis).build();
        var held = limiter.acquire(1).orElseThrow();
        var acquired = new CompletableFuture<Optional<Limiter.Listener>>();
        var thread = new Thread(() -> acquired.complete(limiter.acquire(2)));
        thread.setDaemon(true);
        waiter.set(thread);
        thread.start();
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait();
        }
        held.onSuccess();

        acquired.get(10, TimeUnit.SECONDS).ifPresent(Limiter.Listener::onSuccess);
        assertTrue(one.acquire(3).isPresent(), "the permit is lost");
    }

    @Test
    public void rejectWhenBacklogSizeReached() throws InterruptedException {
        acquireNAsync(blockingLimiter, 14);

        // Small delay to make sure all acquire() calls have been made
        TimeUnit.MILLISECONDS.sleep(250);

        // Next acquire will reject with no delay
        long start = System.nanoTime();
        Optional<Limiter.Listener> listener = blockingLimiter.acquire(null);
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(duration < 2000, "Duration = " + duration);
        assertFalse(listener.isPresent());
    }

    @Test
    public void unblockWhenFullBeforeTimeout() {
        // Acquire all 4 available tokens
        List<Optional<Limiter.Listener>> listeners = acquireN(blockingLimiter, 4);

        // Schedule one to release in 250 msec
        Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory())
                 .schedule(() -> listeners.get(0).get().onSuccess(), 250, TimeUnit.MILLISECONDS);

        // Next acquire will block for 1 second
        long start = System.nanoTime();
        Optional<Limiter.Listener> listener = blockingLimiter.acquire(null);
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        System.out.println("Duration: " + duration + " ms");
        assertTrue(listener.isPresent());
    }

    // @Test - HSH this flaps because of the non-determinism of thread pools n'
    // such. So disabled.
    public void verifyFifoOrder() {
        // Make sure all tokens are acquired
        List<Optional<Limiter.Listener>> firstBatch = acquireN(blockingLimiter, 4);

        // Kick off 5 requests with a small delay to ensure futures are created in the
        // correct order
        List<Integer> values = new CopyOnWriteArrayList<>();
        List<CompletableFuture<Integer>> futures = IntStream.range(0, 5)
                                                            .peek(i -> {
                                                                try {
                                                                    TimeUnit.MILLISECONDS.sleep(50);
                                                                } catch (InterruptedException e) {
                                                                }
                                                            })
                                                            .mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                                                                Optional<Limiter.Listener> listener = blockingLimiter.acquire(
                                                                i + 4);
                                                                if (!listener.isPresent()) {
                                                                    return -1;
                                                                }
                                                                try {
                                                                    return i;
                                                                } finally {
                                                                    listener.get().onSuccess();
                                                                }
                                                            }, executor))
                                                            .peek(future -> future.whenComplete(
                                                            (value, error) -> values.add(value)))
                                                            .collect(Collectors.toList());

        // Release the first batch of tokens
        firstBatch.forEach(listener -> {
            try {
                TimeUnit.MILLISECONDS.sleep(50);
            } catch (InterruptedException e) {
            }
            listener.get().onSuccess();
        });

        // Make sure all requests finished
        futures.forEach(future -> {
            try {
                future.get();
            } catch (Exception e) {
            }
        });

        // Verify that results are in reverse order
        assertEquals(Arrays.asList(4, 3, 2, 1, 0), values);
    }

    private List<Optional<Limiter.Listener>> acquireN(Limiter<Integer> limiter, int N) {
        return IntStream.range(0, N)
                        .mapToObj(i -> limiter.acquire(i))
                        .peek(listener -> assertTrue(listener.isPresent()))
                        .collect(Collectors.toList());
    }

    private List<CompletableFuture<Optional<Limiter.Listener>>> acquireNAsync(Limiter<Integer> limiter, int N) {
        return IntStream.range(0, N)
                        .mapToObj(i -> CompletableFuture.supplyAsync(() -> limiter.acquire(i), executor))
                        .collect(Collectors.toList());
    }
}
