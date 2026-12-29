package com.hellblazer.delos.choam.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * @author Nitesh Kant (nkant@netflix.com)
 */
public class BatchingQueueTest {

    @Test
    public void testBatch() throws Exception {
        var q = newQ();
        String event = "Event1";
        assertTrue(q.offer(event), "batch queue offer failed.");

        var currentBatch = q.getCurrentBatch();
        assertTrue(currentBatch.getEvents().contains(event), "Offered event not in current batch");

        var b = q.take(Duration.ofMillis(100));
        assertNotNull(b, "Batch not available");
    }

    @Test
    public void testQueueFull() throws Exception {
        var q = newQ();
        for (int j = 0; j < 2; j++) {
            for (int i = 0; i < 3; i++) {
                assertTrue(q.offer("event" + j + i), "Batch queue offer failed: " + j + " : " + i);
            }
        }
        assertEquals(6, q.size());
        assertFalse(q.offer("EventToFail"), "Offer not failing when queue is full");
        assertNotNull(q.take(Duration.ofMillis(100)), "No batch available.");
        assertNotNull(q.take(Duration.ofMillis(100)), "No batch available.");
        assertTrue(q.offer("Next"), "Refused with an empty queue");
        assertNull(q.take(Duration.ofMillis(100)), "More taken than in a period");
        q.renew();
        assertEquals(List.of("Next"), q.take(Duration.ofMillis(100)));

    }

    /** The first letter says who an event is from */
    private static BatchingQueue<String> shared(int batches, int batchSize, int maxByteSize) {
        return new BatchingQueue<>(batches, batchSize, String::length, maxByteSize, s -> s.charAt(0));
    }

    private static int fill(BatchingQueue<String> q, String event) {
        var accepted = 0;
        while (q.offer(event)) {
            accepted++;
        }
        return accepted;
    }

    @Test
    public void oneSourceLeavesRoomForTheOthers() {
        var q = shared(9, 100, 10_000);
        assertEquals(800, fill(q, "a"), "all but the last batch");
        assertTrue(q.offer("b"), "refused with nothing waiting");
        assertFalse(q.offer("a"));
        assertTrue(fill(q, "b") >= 75);
        assertTrue(q.offer("c"), "refused with nothing waiting");
    }

    @Test
    public void severalSourcesLeaveRoomTogether() {
        var q = shared(2, 100, 10_000);
        for (var from = 'a'; from < 'd'; from++) {
            fill(q, String.valueOf(from));
        }
        assertTrue(q.size() < 200);
        assertTrue(q.offer("z"), "refused with nothing waiting");
    }

    @Test
    public void bytesCountToo() {
        var q = shared(6, 100, 100);
        assertEquals(10, fill(q, "a".repeat(50)), "all but the last batch");
        assertTrue(q.offer("b".repeat(50)), "refused with nothing waiting");
    }

    @Test
    public void aSourceHasItsShareAgainOnceItsEventsAreTaken() throws Exception {
        var q = shared(5, 100, 10_000);
        assertEquals(400, fill(q, "a"));
        assertTrue(q.offer("b"));
        for (int i = 0; i < 4; i++) {
            assertEquals(100, q.take(Duration.ofMillis(100)).size());
        }
        assertEquals(List.of("b"), q.take(Duration.ofMillis(100)));
        q.renew();
        assertEquals(400, fill(q, "a"));
    }

    @Test
    public void oneSourceAloneCanUseMostOfASingleBatch() {
        assertEquals(80, fill(shared(1, 100, 10_000), "a"));
    }

    private BatchingQueue<String> newQ() {
        return new BatchingQueue<>(2, 3, s -> s.length(), 200);
    }
}
