/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.netflix.concurrency.limits.limiter;

import com.netflix.concurrency.limits.Limiter;
import com.netflix.concurrency.limits.MetricRegistry;
import com.netflix.concurrency.limits.limit.FixedLimit;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author hal.hildebrand
 */
public class SimpleLimiterTest {

    /** A burst is what it is for. Here each of them has seen that nothing is under way before the first is counted */
    @Test
    public void thoseThatAskAtTheSameMomentDoNotGetMoreThanTheLimit() throws Exception {
        final int asking = 16;
        final int limit = 4;
        var together = new CyclicBarrier(asking);
        var limiter = SimpleLimiter.newBuilder()
                                   .limit(FixedLimit.of(limit))
                                   .metricRegistry(sampling(together))
                                   .<Void>build();
        var given = new ArrayList<Limiter.Listener>();
        try (var executor = Executors.newFixedThreadPool(asking)) {
            Callable<Optional<Limiter.Listener>> ask = () -> limiter.acquire(null);
            for (var answer : executor.invokeAll(Collections.nCopies(asking, ask))) {
                answer.get().ifPresent(given::add);
            }
        }
        assertEquals(limit, given.size());
        assertEquals(limit, limiter.getInflight());

        given.forEach(Limiter.Listener::onSuccess);
        assertEquals(0, limiter.getInflight());
    }

    /** Waits with each sample of the calls under way until all have one */
    private static MetricRegistry sampling(CyclicBarrier together) {
        return new MetricRegistry() {
            @Override
            public Counter counter(String id, String... tagNameValuePairs) {
                return () -> {
                };
            }

            @Override
            public SampleListener distribution(String id, String... tagNameValuePairs) {
                return _ -> {
                    try {
                        together.await(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                };
            }

            @Override
            public void gauge(String id, Supplier<Number> supplier, String... tagNameValuePairs) {
            }
        };
    }
}
