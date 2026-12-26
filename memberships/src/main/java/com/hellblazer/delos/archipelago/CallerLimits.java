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
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Limits how many calls of each caller a server answers at a time, all its services together. One caller cannot use up
 * the places of the others, if the server knows who calls: {@link MtlsServer} does, by the certificate. The others go by
 * what the caller says, and take it to be a part of the same system. There is no limit for all callers together. Calls that stream, in either direction, are not
 * counted.
 *
 * @author hal.hildebrand
 */
class CallerLimits implements Limiter<GrpcServerRequestContext> {
    private static final int MAX_CALLERS = 10_000;

    /** In place of a caller */
    static final Object NOT_COUNTED = new Object();

    private static final Listener FREE    = new Listener() {
        @Override
        public void onDropped() {
        }

        @Override
        public void onIgnore() {
        }

        @Override
        public void onSuccess() {
        }
    };
    private static final Object   UNKNOWN = "unknown";

    private final Function<GrpcServerRequestContext, Object>               caller;
    private final LoadingCache<Object, Limiter<GrpcServerRequestContext>> limiters;

    private CallerLimits(Function<GrpcServerRequestContext, Object> caller, Supplier<Limit> limit,
                         MetricRegistry registry) {
        this.caller = caller;
        limiters = CacheBuilder.newBuilder()
                               .maximumSize(MAX_CALLERS)
                               .expireAfterAccess(Duration.ofMinutes(10))
                               .build(new CacheLoader<>() {
                                   @Override
                                   public Limiter<GrpcServerRequestContext> load(Object key) {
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
     * @param caller - who calls, asked in the context of the call. Null if that is not known, those share one limit. It
     *               must not go by what is not proven, or a stranger uses up the places of the one it claims to be
     * @param limit  - asked for each caller, and has to return another one each time
     */
    static ServerInterceptor interceptor(Function<GrpcServerRequestContext, Object> caller, Supplier<Limit> limit,
                                         MetricRegistry registry) {
        return ConcurrencyLimitServerInterceptor.newBuilder(new CallerLimits(caller, limit, registry))
                                                .statusSupplier(() -> Status.RESOURCE_EXHAUSTED.withDescription(
                                                "Server concurrency limit reached"))
                                                .build();
    }

    @Override
    public Optional<Listener> acquire(GrpcServerRequestContext context) {
        var from = caller.apply(context);
        if (from == NOT_COUNTED) {
            return Optional.of(FREE);
        }
        return limiters.getUnchecked(from == null ? UNKNOWN : from).acquire(context);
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
