/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.netflix.concurrency.limits.limiter;

import com.netflix.concurrency.limits.Limiter;
import com.netflix.concurrency.limits.limit.FixedLimit;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
public class SimpleLimiterTest {

    /** A burst is what it is for */
    @Test
    public void thoseThatAskAtTheSameMomentDoNotGetMoreThanTheLimit() throws Exception {
        final int asking = 16;
        final int limit = 4;
        try (var executor = Executors.newFixedThreadPool(asking)) {
            for (int i = 0; i < 2_000; i++) {
                var limiter = SimpleLimiter.newBuilder().limit(FixedLimit.of(limit)).<Void>build();
                var together = new CyclicBarrier(asking);
                Callable<Optional<Limiter.Listener>> ask = () -> {
                    together.await();
                    return limiter.acquire(null);
                };
                var asked = new ArrayList<Callable<Optional<Limiter.Listener>>>();
                for (int j = 0; j < asking; j++) {
                    asked.add(ask);
                }
                var given = new ArrayList<Limiter.Listener>();
                for (var answer : executor.invokeAll(asked)) {
                    answer.get().ifPresent(given::add);
                }
                assertEquals(limit, given.size(), "try: " + i);
                assertEquals(limit, limiter.getInflight());

                given.forEach(Limiter.Listener::onSuccess);
                assertEquals(0, limiter.getInflight());
                assertTrue(limiter.acquire(null).isPresent());
            }
        }
    }
}
