/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.archipelago;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.hellblazer.delos.cryptography.Digest;
import com.netflix.concurrency.limits.Limit;
import com.netflix.concurrency.limits.Limiter;
import com.netflix.concurrency.limits.MetricRegistry;
import com.netflix.concurrency.limits.grpc.server.ConcurrencyLimitServerInterceptor;
import com.netflix.concurrency.limits.grpc.server.GrpcServerLimiterBuilder;
import com.netflix.concurrency.limits.grpc.server.GrpcServerRequestContext;
import io.grpc.ServerInterceptor;
import io.grpc.Status;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Limits how many calls of each caller a server answers at a time, all its services together. One caller cannot use up
 * the places of the others, if the server knows who calls: {@link MtlsServer} does, by the certificate. The others go by
 * what the caller says. There is no limit for all callers together. Calls that stream, in either direction, are not
 * counted.
 *
 * @author hal.hildebrand
 */
class CallerLimits implements Limiter<GrpcServerRequestContext> {
    private static final int MAX_CALLERS = 10_000;

    private final Supplier<Digest>                                         caller;
    private final LoadingCache<Digest, Limiter<GrpcServerRequestContext>> limiters;

    private CallerLimits(Supplier<Digest> caller, Supplier<Limit> limit, MetricRegistry registry) {
        this.caller = caller;
        limiters = CacheBuilder.newBuilder()
                               .maximumSize(MAX_CALLERS)
                               .expireAfterAccess(Duration.ofMinutes(10))
                               .build(new CacheLoader<>() {
                                   @Override
                                   public Limiter<GrpcServerRequestContext> load(Digest key) {
                                       var builder = new GrpcServerLimiterBuilder().named("callers")
                                                                                   .limit(limit.get());
                                       if (registry != null) {
                                           builder.metricRegistry(new Sums(registry));
                                       }
                                       return builder.build();
                                   }
                               });
    }

    /**
     * @param caller - asked in the context of the call, null if it is not known who calls. Those share one limit
     * @param limit  - asked for each caller, and has to return another one each time
     */
    static ServerInterceptor interceptor(Supplier<Digest> caller, Supplier<Limit> limit, MetricRegistry registry) {
        return ConcurrencyLimitServerInterceptor.newBuilder(new CallerLimits(caller, limit, registry))
                                                .statusSupplier(() -> Status.RESOURCE_EXHAUSTED.withDescription(
                                                "Server concurrency limit reached"))
                                                .build();
    }

    @Override
    public Optional<Listener> acquire(GrpcServerRequestContext context) {
        var from = caller.get();
        return limiters.getUnchecked(from == null ? Digest.NONE : from).acquire(context);
    }

    /** The callers are counted together. The limit of one of them says nothing about the server */
    private record Sums(MetricRegistry registry) implements MetricRegistry {
        @Override
        public Counter counter(String id, String... tagNameValuePairs) {
            return registry.counter(id, tagNameValuePairs);
        }

        @Override
        public SampleListener distribution(String id, String... tagNameValuePairs) {
            return registry.distribution(id, tagNameValuePairs);
        }

        @Override
        public void gauge(String id, Supplier<Number> supplier, String... tagNameValuePairs) {
        }
    }
}
