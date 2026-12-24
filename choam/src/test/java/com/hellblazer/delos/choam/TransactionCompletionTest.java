/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.test.proto.ByteMessage;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TransactionCompletionTest {
    @Test
    void rejectsARoundOneTransactionShortEvenWhenEveryWorkerFinished() throws Exception {
        var healthy = mock(Session.class);
        when(healthy.submit(any(ByteMessage.class), any(Duration.class))).thenReturn(completedFuture(null));
        var failing = mock(Session.class);
        when(failing.submit(any(ByteMessage.class), any(Duration.class)))
            .thenReturn(completedFuture(null))
            .thenReturn(completedFuture(null))
            .thenReturn(completedFuture(null))
            .thenReturn(failedFuture(new TimeoutException()));

        try (var scheduler = Executors.newSingleThreadScheduledExecutor()) {
            var gate = new CountDownLatch(10);
            var workers = new ArrayList<Transactioneer>();
            for (int i = 0; i < 10; i++) {
                var worker = new Transactioneer(scheduler, i == 0 ? failing : healthy, Duration.ofSeconds(3), 5, gate);
                workers.add(worker);
                // Supply the first success directly to skip the scheduled startup delay.
                worker.decorate(completedFuture(null));
            }

            var failure = assertThrows(AssertionError.class,
                () -> DeadlockDetectionTest.awaitCompletion(gate, workers, 5, 10, () -> "mixed round"));
            assertEquals(0, gate.getCount());
            assertTrue(failure.getMessage().contains("49/50"), failure::getMessage);
        }
    }

    @Test
    void acceptsSuccessfulRetries() throws Exception {
        var session = mock(Session.class);
        when(session.submit(any(ByteMessage.class), any(Duration.class))).thenReturn(completedFuture(null));
        try (var scheduler = Executors.newSingleThreadScheduledExecutor()) {
            var gate = new CountDownLatch(1);
            var worker = new Transactioneer(scheduler, session, Duration.ofSeconds(3), 1, gate);
            worker.decorate(failedFuture(new TimeoutException()));
            DeadlockDetectionTest.awaitCompletion(gate, List.of(worker), 1, 10, () -> "retry");
        }
    }
}
