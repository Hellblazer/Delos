/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.ring;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Multiset;
import com.hellblazer.delos.archipelago.Link;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * @author hal.hildebrand
 */
public class SliceIterator<Comm extends Link> {
    private static final Logger log = LoggerFactory.getLogger(SliceIterator.class);

    private final    CommonCommunications<Comm, ?> comm;
    private final    String                        label;
    private final    SigningMember                 member;
    private final    List<? extends Member>        slice;
    private final    ScheduledExecutorService      scheduler;
    private final    int                           majority;
    private final    Map<Member, AtomicInteger>    retryCountPerMember;
    private volatile Member                        current;
    private volatile Iterator<? extends Member>    currentIteration;
    private volatile int                           i;
    private volatile boolean                       majoritySucceed = false;
    private volatile boolean                       majorityFailed;
    private volatile int                           maxRetriesPerMember = Integer.MAX_VALUE;
    private volatile boolean                       atOnce;

    public SliceIterator(String label, SigningMember member, Collection<? extends Member> slice,
                         CommonCommunications<Comm, ?> comm) {
        this(label, member, slice, comm, Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));
    }

    public SliceIterator(String label, SigningMember member, Collection<? extends Member> s,
                         CommonCommunications<Comm, ?> comm, ScheduledExecutorService scheduler) {
        this(label, member, s, comm, scheduler, -1);
    }

    public SliceIterator(String label, SigningMember member, Collection<? extends Member> s,
                         CommonCommunications<Comm, ?> comm, ScheduledExecutorService scheduler, int majority) {
        assert member != null && s != null && comm != null;
        assert !s.stream().filter(Objects::nonNull).toList().isEmpty() : "All elements must be non-null: " + s;
        this.label = label;
        this.member = member;
        this.slice = new CopyOnWriteArrayList<>(s);
        this.comm = comm;
        this.scheduler = scheduler;
        this.majority = majority;
        this.retryCountPerMember = new ConcurrentHashMap<>();
        Entropy.secureShuffle(this.slice);
        this.currentIteration = slice.iterator();
        log.debug("Slice for: <{}> is: {} on: {}", label, slice.stream().map(Member::getId).toList(), member.getId());
    }

    /**
     * Ask all members of the slice at the same time instead of one after another, each of them once. A member that does
     * not answer then takes no time from the others. The answers are still handled one after another, in the order they
     * come in. The frequency of the iteration has no meaning in this case.
     *
     * @return the receiver
     */
    public SliceIterator<Comm> atOnce() {
        atOnce = true;
        return this;
    }

    public <T> void iterate(Function<Comm, T> round, SlicePredicateHandler<T, Comm> handler, Runnable onComplete,
                            Duration frequency) {
        iterate(null, round, handler, onComplete, frequency, null);
    }

    public <T> void iterate(Runnable onMajority, Function<Comm, T> round, SlicePredicateHandler<T, Comm> handler,
                            Runnable onComplete, Duration frequency, Runnable failedMajority) {
        log.trace("Starting iteration of: <{}> on: {}", label, member.getId());
        var tally = new AtomicInteger(0);
        if (atOnce) {
            askAll(onMajority, round, handler, onComplete, tally, failedMajority);
            return;
        }
        Threads.start(scheduler, Utils.wrapped(
              () -> internalIterate(round, onMajority, handler, onComplete, tally, failedMajority, frequency), log));
    }

    public <T> void iterate(Function<Comm, T> round, SlicePredicateHandler<T, Comm> handler, Duration frequency) {
        iterate(round, handler, null, frequency);
    }

    /**
     * Set maximum retry attempts per member. Prevents infinite retry loops.
     * Default is unlimited (Integer.MAX_VALUE).
     *
     * @param max maximum retries per member (must be positive)
     * @throws IllegalArgumentException if max <= 0
     */
    public void setMaxRetriesPerMember(int max) {
        if (max <= 0) {
            throw new IllegalArgumentException("maxRetriesPerMember must be positive: " + max);
        }
        this.maxRetriesPerMember = max;
        log.debug("Set max retries per member to {} for: <{}> on: {}", max, label, member.getId());
    }

    /**
     * Get current max retries per member configuration.
     */
    public int getMaxRetriesPerMember() {
        return maxRetriesPerMember;
    }

    /**
     * Check if all members have exhausted their retry limits.
     */
    private boolean allMembersExhausted() {
        if (maxRetriesPerMember == Integer.MAX_VALUE) {
            return false; // Unlimited retries
        }
        return slice.stream()
                    .allMatch(m -> retryCountPerMember.getOrDefault(m, new AtomicInteger(0))
                                                       .get() >= maxRetriesPerMember);
    }

    /**
     * Asynchronously collect valid responses from slice members until the required count is reached.
     *
     * @param round         function to invoke on each member's communication link
     * @param isValid       predicate to determine if a response should be collected
     * @param requiredCount minimum number of valid responses needed for success
     * @param frequency     delay between iteration attempts
     * @param timeout       maximum time to wait for quorum
     * @param <T>           the response type
     * @return a CompletableFuture that completes with the collected responses on success,
     *         or completes exceptionally with QuorumException if quorum not reached,
     *         or TimeoutException if timeout exceeded
     */
    public <T> CompletableFuture<Set<T>> collectAsync(Function<Comm, T> round, Predicate<T> isValid, int requiredCount,
                                                      Duration frequency, Duration timeout) {
        if (requiredCount <= 0) {
            throw new IllegalArgumentException("requiredCount must be positive: " + requiredCount);
        }
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }

        var future = new CompletableFuture<Set<T>>();
        var collected = ConcurrentHashMap.<T>newKeySet();

        // Set up timeout
        var timeoutTask = scheduler.schedule(() -> {
            if (!future.isDone()) {
                future.completeExceptionally(
                new TimeoutException("Collect timed out after " + timeout));
            }
        }, timeout.toNanos(), TimeUnit.NANOSECONDS);

        // Cancel timeout when future completes
        future.whenComplete((result, error) -> timeoutTask.cancel(false));

        SlicePredicateHandler<T, Comm> handler = (result, tally, link, m) -> {
            if (future.isDone()) {
                return false; // Stop iteration
            }

            // Check if all members exhausted retries
            if (link == null && allMembersExhausted()) {
                log.warn("All members exhausted retry limits for collect: <{}> on: {}", label, member.getId());
                future.completeExceptionally(
                new QuorumException("Retry limits exhausted", requiredCount, collected.size()));
                return false; // Stop iteration
            }

            result.filter(isValid).ifPresent(r -> {
                if (collected.add(r)) {
                    tally.incrementAndGet();
                }
            });

            if (collected.size() >= requiredCount) {
                future.complete(Set.copyOf(collected));
                return false; // Stop iteration
            }

            return true; // Continue
        };

        Runnable onComplete = () -> {
            if (!future.isDone()) {
                future.completeExceptionally(new QuorumException(requiredCount, collected.size()));
            }
        };

        iterate(round, handler, onComplete, frequency);

        return future;
    }

    /**
     * Asynchronously collect votes from slice members and return the first answer that enough of them agree on. Answers
     * agree if they are equal.
     *
     * @see #voteAsync(Function, Function, int, Duration, Duration)
     */
    public <T> CompletableFuture<T> voteAsync(Function<Comm, T> round, int requiredCount, Duration frequency,
                                              Duration timeout) {
        return voteAsync(round, Function.identity(), requiredCount, frequency, timeout);
    }

    /**
     * Asynchronously collect votes from slice members and return the first answer that enough of them agree on.
     *
     * @param agreeOn       what members have to agree on. Of the answers that agree, the most frequent one is returned
     * @param round         function to invoke on each member's communication link
     * @param requiredCount number of members that must give the same answer
     * @param frequency     delay between iteration attempts
     * @param timeout       maximum time to wait for votes
     * @param <T>           the vote type (must have proper equals/hashCode)
     * @return a CompletableFuture that completes with the winning vote on success,
     *         or completes exceptionally with QuorumException if quorum not reached,
     *         or TimeoutException if timeout exceeded
     */
    public <T> CompletableFuture<T> voteAsync(Function<Comm, T> round, Function<? super T, ?> agreeOn,
                                              int requiredCount, Duration frequency, Duration timeout) {
        if (requiredCount <= 0) {
            throw new IllegalArgumentException("requiredCount must be positive: " + requiredCount);
        }
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }

        var future = new CompletableFuture<T>();
        // HashMultiset is not thread-safe. Synchronization is required because
        // iterations run concurrently in virtual threads (see internalIterate line 331).
        Multiset<Object> votes = HashMultiset.create();
        Map<Object, Multiset<T>> answers = new HashMap<>();
        var lock = new Object();

        // Set up timeout
        var timeoutTask = scheduler.schedule(() -> {
            if (!future.isDone()) {
                future.completeExceptionally(new TimeoutException("Vote timed out after " + timeout));
            }
        }, timeout.toNanos(), TimeUnit.NANOSECONDS);

        // Cancel timeout when future completes
        future.whenComplete((result, error) -> timeoutTask.cancel(false));

        SlicePredicateHandler<T, Comm> handler = (result, tally, link, m) -> {
            if (future.isDone()) {
                return false; // Stop iteration
            }

            // Check if all members exhausted retries
            if (link == null && allMembersExhausted()) {
                log.warn("All members exhausted retry limits for vote: <{}> on: {}", label, member.getId());
                synchronized (lock) {
                    future.completeExceptionally(
                    new QuorumException("Retry limits exhausted", requiredCount, agreement(votes)));
                }
                return false; // Stop iteration
            }

            result.ifPresent(vote -> {
                final var key = agreeOn.apply(vote);
                T agreed = null;
                synchronized (lock) {
                    votes.add(key);
                    var same = answers.computeIfAbsent(key, _ -> HashMultiset.create());
                    same.add(vote);
                    if (votes.count(key) >= requiredCount) {
                        agreed = same.entrySet()
                                     .stream()
                                     .max(Comparator.comparingInt(Multiset.Entry::getCount))
                                     .map(Multiset.Entry::getElement)
                                     .orElse(vote);
                    }
                }
                tally.incrementAndGet();

                if (agreed != null) {
                    future.complete(agreed);
                }
            });

            return !future.isDone(); // Continue if not done
        };

        Runnable onComplete = () -> {
            if (!future.isDone()) {
                synchronized (lock) {
                    // Quorum not reached - fail consistently with collectAsync behavior
                    future.completeExceptionally(new QuorumException(requiredCount, agreement(votes)));
                }
            }
        };

        iterate(round, handler, onComplete, frequency);

        return future;
    }

    /**
     * @return the number of votes for the most frequent answer
     */
    private static <T> int agreement(Multiset<T> votes) {
        return votes.entrySet().stream().mapToInt(Multiset.Entry::getCount).max().orElse(0);
    }

    private <T> void internalIterate(Function<Comm, T> round, Runnable onMajority,
                                     SlicePredicateHandler<T, Comm> handler, Runnable onComplete, AtomicInteger tally,
                                     Runnable failedMajority, Duration frequency) {
        Runnable proceed = () -> internalIterate(round, onMajority, handler, onComplete, tally, failedMajority, frequency);

        var c = i + 1;
        i = c;
        Consumer<Boolean> allowed = allow -> proceed(onMajority, allow, proceed, tally, onComplete, frequency,
                                                     failedMajority);
        try (Comm link = next()) {
            if (link == null || link.getMember() == null) {
                log.trace("No link for iteration: {} of: <{}> on: {}", c, label, member.getId());
                allowed.accept(handle(handler, Optional.empty(), tally, null, null));
                return;
            }
            var targetMember = link.getMember();
            log.trace("Iteration: {} of: <{}> to: {} on: {}", c, label, targetMember.getId(), member.getId());
            T result = null;
            try {
                result = round.apply(link);
                recordAttempt(targetMember); // Record attempt after RPC call
            } catch (StatusRuntimeException e) {
                recordAttempt(targetMember); // Record attempt even on failure
                switch (e.getStatus().getCode()) {
                case UNAVAILABLE:
                    log.trace("Unhandled: {} applying: <{}> slice to: {} iteration: {} on: {}", e, label,
                              targetMember.getId(), c, member.getId());
                    break;
                default:
                    log.debug("Unhandled: {} applying: <{}> slice to: {} iteration: {} on: {}", e, label,
                              targetMember.getId(), c, member.getId());
                    break;
                }
            } catch (Throwable e) {
                recordAttempt(targetMember); // Record attempt even on exception
                log.debug("Unhandled: {} applying: <{}> slice to: {} iteration: {} on: {}", e, label,
                          targetMember.getId(), c, member.getId());
            }
            allowed.accept(handle(handler, Optional.ofNullable(result), tally, link, targetMember));
        } catch (IOException e) {
            log.debug("Error closing", e);
        }
    }

    /** @return whether to go on, as after an answer that cannot be handled: the others are to be asked, and there is an end */
    private <T> boolean handle(SlicePredicateHandler<T, Comm> handler, Optional<T> answer, AtomicInteger tally, Comm link,
                               Member from) {
        try {
            return handler.handle(answer, tally, link, from);
        } catch (Throwable e) {
            log.error("Unable to handle an answer to: <{}> on: {}", label, member.getId(), e);
            return true;
        }
    }

    private <T> void askAll(Runnable onMajority, Function<Comm, T> round, SlicePredicateHandler<T, Comm> handler,
                            Runnable onComplete, AtomicInteger tally, Runnable failedMajority) {
        var answers = new Answers<>(onMajority, handler, onComplete, tally, failedMajority);
        for (var m : slice) {
            Threads.start(scheduler, Utils.wrapped(() -> {
                try (Comm link = linkFor(m)) {
                    T result = null;
                    if (link != null && link.getMember() != null) {
                        try {
                            result = round.apply(link);
                        } catch (Throwable e) {
                            log.debug("Unhandled: {} applying: <{}> slice to: {} on: {}", e, label, m.getId(),
                                      member.getId());
                        }
                        answers.add(Optional.ofNullable(result), link, m);
                    } else {
                        answers.add(Optional.empty(), null, null);
                    }
                } catch (IOException e) {
                    log.debug("Error closing", e);
                }
            }, log));
        }
    }

    private Comm linkFor(Member m) {
        try {
            return comm.connect(m);
        } catch (Throwable e) {
            log.error("error opening connection of: <{}> to {}: {} on: {}", label, m.getId(),
                      (e.getCause() != null ? e.getCause() : e).getMessage(), member.getId());
        }
        return null;
    }

    private Comm next() {
        // Loop to find a member that hasn't exhausted retries
        while (true) {
            if (!currentIteration.hasNext()) {
                Entropy.secureShuffle(slice);
                currentIteration = slice.iterator();
            }
            if (!currentIteration.hasNext()) {
                return null; // Empty slice
            }

            // Check if all members exhausted before trying to get next
            if (allMembersExhausted()) {
                log.warn("All members have exhausted retry limits for: <{}> on: {}", label, member.getId());
                return null; // Signal exhaustion
            }

            current = currentIteration.next();

            // Check retry limit for this member BEFORE attempting
            var retryCount = retryCountPerMember.computeIfAbsent(current, _ -> new AtomicInteger(0));
            var currentRetries = retryCount.get();

            if (currentRetries >= maxRetriesPerMember) {
                log.debug("Member {} has reached max retries ({}) for: <{}> on: {}", current.getId(),
                          maxRetriesPerMember, label, member.getId());
                // Skip this member and try next in loop
                continue;
            }

            // Found a member within retry limit
            return linkFor(current);
        }
    }

    /**
     * Record that an attempt was made to contact the current member.
     * Called after each RPC attempt (success or failure).
     */
    private void recordAttempt(Member m) {
        if (m == null) {
            return;
        }
        var retryCount = retryCountPerMember.computeIfAbsent(m, _ -> new AtomicInteger(0));
        var newCount = retryCount.incrementAndGet();

        if (newCount == maxRetriesPerMember - 1) {
            log.warn("Member {} approaching max retries ({}/{}) for: <{}> on: {}", m.getId(), newCount,
                     maxRetriesPerMember, label, member.getId());
        }
    }

    private void proceed(Runnable onMajority, final boolean allow, Runnable proceed, AtomicInteger tally,
                         Runnable onComplete, Duration frequency, Runnable failedMajority) {
        log.trace("Determining continuation for: <{}> final itr: {} allow: {} on: {}", label,
                  !currentIteration.hasNext(), allow, member.getId());
        if (allow && onMajority != null && !majoritySucceed && tally.get() >= majority) {
            // Checked before anything else: the last member asked may be the one that completes the majority
            majoritySucceed = true;
            log.debug("Obtained: {} majority of: {} tally: {} on: {}", current, label, tally.get(), member.getId());
            Utils.wrapped(onMajority, log).run();
        }
        if (!currentIteration.hasNext() && allow) {
            if (failedMajority != null && !majorityFailed) {
                if (tally.get() < majority) {
                    majorityFailed = true;
                    log.debug("Failed to obtain majority for: {} tally: {} required: {} on: {}", label, tally.get(),
                              majority, member.getId());
                    Utils.wrapped(failedMajority, log).run();
                }
            }
            log.trace("Final iteration of: <{}> on: {}", label, member.getId());
            if (onComplete != null) {
                log.trace("Completing iteration for: {} on: {}", label, member.getId());
                onComplete.run();
            }
        } else if (allow) {
            log.trace("Proceeding for: <{}> on: {}", label, member.getId());
            try {
                scheduler.schedule(() -> Threads.start(scheduler, Utils.wrapped(proceed, log)), frequency.toNanos(),
                                   TimeUnit.NANOSECONDS);
            } catch (RejectedExecutionException e) {
                // ignore
            }
        } else {
            log.trace("Termination for: <{}> on: {}", label, member.getId());
        }
    }

    /** Handles the answers of members that are asked at the same time, one after another */
    private class Answers<T> {
        private final SlicePredicateHandler<T, Comm> handler;
        private final Lock                           lock      = new ReentrantLock();
        private final Runnable                       onComplete;
        private final Runnable                       onMajority;
        private final Runnable                       onFailedMajority;
        private final AtomicInteger                  tally;
        private       int                            remaining = slice.size();
        private       boolean                        stopped;

        private Answers(Runnable onMajority, SlicePredicateHandler<T, Comm> handler, Runnable onComplete,
                        AtomicInteger tally, Runnable onFailedMajority) {
            this.onMajority = onMajority;
            this.handler = handler;
            this.onComplete = onComplete;
            this.tally = tally;
            this.onFailedMajority = onFailedMajority;
        }

        private void add(Optional<T> answer, Comm link, Member from) {
            lock.lock();
            try {
                remaining--;
                if (stopped) {
                    return;
                }
                if (!handle(handler, answer, tally, link, from)) {
                    stopped = true;
                    return;
                }
                if (onMajority != null && !majoritySucceed && tally.get() >= majority) {
                    majoritySucceed = true;
                    Utils.wrapped(onMajority, log).run();
                }
                if (remaining == 0) {
                    if (onFailedMajority != null && tally.get() < majority) {
                        majorityFailed = true;
                        Utils.wrapped(onFailedMajority, log).run();
                    }
                    if (onComplete != null) {
                        onComplete.run();
                    }
                }
            } finally {
                lock.unlock();
            }
        }
    }

    @FunctionalInterface
    public interface SlicePredicateHandler<T, Comm> {
        boolean handle(Optional<T> result, AtomicInteger tally, Comm communications, Member member);
    }
}
