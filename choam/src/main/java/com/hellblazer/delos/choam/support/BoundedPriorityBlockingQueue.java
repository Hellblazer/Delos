/*
 * Copyright (c) 2025, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * A thread-safe bounded priority queue implementation.
 * <p>
 * This queue enforces a limit on the number of elements, and on what they weigh together, to prevent unbounded memory
 * growth. When the queue is full, {@link #offer(Object)} returns false rather than blocking or throwing an exception. An
 * empty queue takes any element.
 * <p>
 * Elements are ordered according to their natural ordering (if they implement {@link Comparable}) or by a
 * {@link Comparator} provided at queue construction time.
 *
 * @param <T> the type of elements held in this queue
 * @author hal.hildebrand
 */
public class BoundedPriorityBlockingQueue<T> {

    private final int              capacity;
    private final Condition        notEmpty;
    private final ReentrantLock    lock;
    private final PriorityQueue<T> queue;
    private final Comparator<? super T> order;
    private final long                      maxWeight;
    private final ToLongFunction<? super T> weigher;
    private       long                      weight;

    /**
     * Creates a BoundedPriorityBlockingQueue with the specified capacity and natural ordering.
     *
     * @param capacity the maximum number of elements this queue can hold
     * @throws IllegalArgumentException if capacity <= 0
     */
    public BoundedPriorityBlockingQueue(int capacity) {
        this(capacity, null);
    }

    /**
     * Creates a BoundedPriorityBlockingQueue with the specified capacity and comparator.
     *
     * @param capacity   the maximum number of elements this queue can hold
     * @param comparator the comparator to use for ordering elements, or null for natural ordering
     * @throws IllegalArgumentException if capacity <= 0
     */
    public BoundedPriorityBlockingQueue(int capacity, Comparator<? super T> comparator) {
        this(capacity, comparator, Long.MAX_VALUE, _ -> 0);
    }

    /**
     * @param maxWeight the most that the elements may weigh together
     * @param weigher   what an element weighs, always the same
     */
    public BoundedPriorityBlockingQueue(int capacity, Comparator<? super T> comparator, long maxWeight,
                                        ToLongFunction<? super T> weigher) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive");
        }
        if (maxWeight <= 0) {
            throw new IllegalArgumentException("Weight must be positive");
        }
        this.capacity = capacity;
        this.maxWeight = maxWeight;
        this.weigher = weigher;
        this.order = comparator == null ? natural() : comparator;
        this.queue = new PriorityQueue<>(order);
        this.lock = new ReentrantLock();
        this.notEmpty = lock.newCondition();
    }

    @SuppressWarnings("unchecked")
    private static <T> Comparator<T> natural() {
        return (Comparator<T>) Comparator.naturalOrder();
    }

    /**
     * Returns the maximum capacity of this queue.
     *
     * @return the capacity
     */
    public int capacity() {
        return capacity;
    }

    /**
     * Inserts the specified element into this queue if it is possible to do so without exceeding the capacity.
     *
     * @param element the element to add
     * @return true if the element was added, false if the queue is full
     * @throws NullPointerException if the specified element is null
     */
    public boolean offer(T element) {
        if (element == null) {
            throw new NullPointerException("Element cannot be null");
        }

        lock.lock();
        try {
            if (!queue.isEmpty() && (queue.size() >= capacity || weight + weigher.applyAsLong(element) > maxWeight)) {
                return false;
            }
            queue.add(element);
            weight += weigher.applyAsLong(element);
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Add the element. When the queue is full, first discard every element which matches. If that is not enough, those
     * that yield make room for one that does not, the greatest first. Among their like, elements make room only for one
     * that is less. Those that yield get no more than half of the queue, as long as there is another element in it.
     *
     * @param yields whether an element gives way to those for which this does not hold
     * @return true if the element was added
     */
    public boolean offerDisplacingGreatest(T element, Predicate<? super T> discardable, Predicate<? super T> yields) {
        lock.lock();
        try {
            var yielding = yields.test(element);
            if (hasRoomFor(element, yielding, yields)) {
                return offer(element);
            }
            if (queue.removeIf(discardable)) {
                weight = queue.stream().mapToLong(weigher).sum();
            }
            var size = weigher.applyAsLong(element);
            var room = roomFor(yielding, yields);
            // The greatest of those that yield first, then of the others
            var victims = queue.stream()
                               .filter(e -> yielding ? yields.test(e) && order.compare(element, e) < 0
                                                     : yields.test(e) || order.compare(element, e) < 0)
                               .sorted(Comparator.<T, Boolean>comparing(yields::test).thenComparing(order).reversed())
                               .iterator();
            Set<T> displaced = Collections.newSetFromMap(new IdentityHashMap<>());
            while (!room.takes(size, capacity, maxWeight) && victims.hasNext()) {
                var victim = victims.next();
                displaced.add(victim);
                room = room.without(weigher.applyAsLong(victim), yields.test(victim));
            }
            if (!room.takes(size, capacity, maxWeight)) {
                return false;
            }
            if (!displaced.isEmpty()) {
                queue.removeIf(displaced::contains);
                weight = queue.stream().mapToLong(weigher).sum();
            }
            return offer(element);
        } finally {
            lock.unlock();
        }
    }

    /** As {@link #offerDisplacingGreatest(Object, Predicate, Predicate)}, where no element yields */
    public boolean offerDisplacingGreatest(T element, Predicate<? super T> discardable) {
        return offerDisplacingGreatest(element, discardable, _ -> false);
    }

    private boolean hasRoomFor(T element, boolean yielding, Predicate<? super T> yields) {
        return roomFor(yielding, yields).takes(weigher.applyAsLong(element), capacity, maxWeight);
    }

    private Room roomFor(boolean yielding, Predicate<? super T> yields) {
        if (!yielding) {
            return new Room(queue.size(), weight, 0, 0, false);
        }
        int count = 0;
        long weighing = 0;
        for (var e : queue) {
            if (yields.test(e)) {
                count++;
                weighing += weigher.applyAsLong(e);
            }
        }
        return new Room(queue.size(), weight, count, weighing, true);
    }

    /**
     * @param count    of all elements
     * @param weight   of all elements
     * @param yielding how many of them yield
     * @param light    what these weigh
     * @param half     whether it is for one that yields
     */
    private record Room(int count, long weight, int yielding, long light, boolean half) {
        boolean takes(long size, int capacity, long maxWeight) {
            if (count == 0) {
                return true;
            }
            if (count >= capacity || weight + size > maxWeight) {
                return false;
            }
            return !half || yielding == 0 || yielding < Math.max(1, capacity / 2) && light + size <= maxWeight / 2;
        }

        Room without(long size, boolean yields) {
            return new Room(count - 1, weight - size, yields ? yielding - 1 : yielding, yields ? light - size : light, half);
        }
    }

    /** @return whether this very element is in the queue */
    public boolean holds(T element) {
        lock.lock();
        try {
            for (var e : queue) {
                if (e == element) {
                    return true;
                }
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, or returns null if this queue is empty.
     *
     * @return the head of this queue, or null if empty
     */
    public T poll() {
        lock.lock();
        try {
            return taken(queue.poll());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Retrieves and removes the head of this queue, waiting up to the specified time if necessary for an element to
     * become available.
     *
     * @param timeout how long to wait before giving up
     * @param unit    the time unit of the timeout
     * @return the head of this queue, or null if the timeout elapsed
     * @throws InterruptedException if interrupted while waiting
     */
    public T poll(long timeout, TimeUnit unit) throws InterruptedException {
        var nanos = unit.toNanos(timeout);
        lock.lockInterruptibly();
        try {
            while (queue.isEmpty()) {
                if (nanos <= 0) {
                    return null;
                }
                nanos = notEmpty.awaitNanos(nanos);
            }
            return taken(queue.poll());
        } finally {
            lock.unlock();
        }
    }

    private T taken(T element) {
        if (element != null) {
            weight -= weigher.applyAsLong(element);
        }
        return element;
    }

    /**
     * Returns the number of additional elements this queue can accept without blocking.
     *
     * @return the remaining capacity
     */
    public int remainingCapacity() {
        lock.lock();
        try {
            return capacity - queue.size();
        } finally {
            lock.unlock();
        }
    }

    /** @return true if an element of this queue matches */
    public boolean contains(Predicate<? super T> matching) {
        lock.lock();
        try {
            return queue.stream().anyMatch(matching);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the number of elements in this queue.
     *
     * @return the number of elements
     */
    public int size() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }
}
