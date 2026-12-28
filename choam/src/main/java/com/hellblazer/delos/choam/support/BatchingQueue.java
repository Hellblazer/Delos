package com.hellblazer.delos.choam.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

public class BatchingQueue<T> {
    private final static Logger                       log        = LoggerFactory.getLogger(BatchingQueue.class);
    private final        int                          batchSize;
    private final        Batch                        currentBatch;
    private final        int                          limit;
    private final        ReentrantLock                lock;
    private final        int                          maxByteSize;
    private final        LinkedBlockingQueue<List<T>> oldBatches = new LinkedBlockingQueue<>();
    private final        Function<T, Integer>         sizer;
    private              int                          added;
    private              boolean                      last; // period
    private              int                          size;
    private              int                          taken;

    public BatchingQueue(int limit, int batchSize, Function<T, Integer> sizer, int maxByteSize) {
        this.limit = limit;
        this.batchSize = batchSize;
        this.maxByteSize = maxByteSize;
        this.sizer = sizer;
        this.currentBatch = createNewBatch();
        lock = new ReentrantLock();
        added = 1;
        taken = 0;
    }

    public int added() {
        lock.lock();
        try {
            return added;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Start a new period: the limit of takes applies afresh. What was offered and not yet taken stays queued.
     */
    public void renew() {
        lock.lock();
        try {
            added = oldBatches.size() + 1;
            taken = 0;
            last = false;
        } finally {
            lock.unlock();
        }
    }

    /** There may be no period after this one: until it is renewed there is room only for what can still be taken in it */
    public void last() {
        lock.lock();
        try {
            last = true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * What comes after the last take of a period waits for the next one, if there is one. There is room for as many batches
     * as can be taken in a period.
     *
     * @return false if there is no room, or the event does not fit into a batch
     */
    public boolean offer(T event) {
        lock.lock();
        try {
            return currentBatch.addEvent(event);
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return size;
        } finally {
            lock.unlock();
        }
    }

    public List<T> take(Duration timeout) throws InterruptedException {
        lock.lock();
        try {
            if (taken == limit) {
                log.trace("Batch limit achieved size: {} added: {} taken: {}", size, added, taken);
                return null;
            }
            List<T> batch;
            if (oldBatches.isEmpty() && !currentBatch.events.isEmpty()) {
                batch = new ArrayList<>(currentBatch.events);
                currentBatch.clear();
                size -= batch.size();
                added++;
                taken++;
                log.trace("Taking events: {} new size: {} added: {} taken: {}", batch.size(), size, added, taken);
                return batch;
            }
            taken++;
        } finally {
            lock.unlock();
        }

        List<T> batch = oldBatches.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        lock.lock();
        try {
            if (batch == null) {
                log.trace("No events to take, size: {} added: {} taken: {}", size, added, taken);
                return null;
            }
            size -= batch.size();
            log.trace("Taking events: {} new size: {} added: {} taken: {}", batch.size(), size, added, taken);
            return batch;
        } finally {
            lock.unlock();
        }
    }

    public int taken() {
        lock.lock();
        try {
            return taken;
        } finally {
            lock.unlock();
        }
    }

    Batch getCurrentBatch() {
        return currentBatch;
    }

    private Batch createNewBatch() {
        return new Batch();
    }

    private boolean reapCurrentBatch() {
        if (oldBatches.size() + 2 > room()) {
            return false;
        }

        oldBatches.offer(new ArrayList<>(currentBatch.events));
        added++;
        currentBatch.clear();
        return true;
    }

    /** How many batches may wait, the one being filled included */
    private int room() {
        return last ? limit - taken : limit;
    }

    public class Batch {
        private final List<T> events = new ArrayList<>();
        private       int     byteSize;

        public Iterator<T> iterator() {
            return events.iterator();
        }

        @Override
        public String toString() {
            return String.format("Batch [bytes=%s, size=%s]", byteSize, events.size());
        }

        List<T> getEvents() {
            return events;
        }

        private boolean addEvent(T event) {
            if (oldBatches.size() + 1 > room()) {
                return false;
            }
            final var eventSize = sizer.apply(event);
            if (eventSize > maxByteSize) {
                log.trace("rejecting event of: {} bytes, more than a batch: {}", eventSize, maxByteSize);
                return false;
            }
            if (events.size() == batchSize) {
                if (!reapCurrentBatch()) {
                    log.trace("rejecting event size: {} added: {} taken: {}", size, added, taken);
                    return false;
                }
            }
            if (byteSize + eventSize > maxByteSize) {
                if (!reapCurrentBatch()) {
                    log.trace("rejecting event size: {} added: {} taken: {}", size, added, taken);
                    return false;
                }
            }

            final var add = events.add(event);
            if (add) {
                size = size + 1;
                byteSize += eventSize;
                log.trace("adding event: {} size: {} added: {} taken: {}", eventSize, size, added, taken);
            }
            return add;

        }

        private void clear() {
            events.clear();
            byteSize = 0;
        }
    }
}
