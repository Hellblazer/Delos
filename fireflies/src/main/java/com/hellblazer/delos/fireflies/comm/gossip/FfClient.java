/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies.comm.gossip;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.fireflies.FireflyMetrics;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 * @since 220
 */
public class FfClient implements Fireflies {
    /**
     * The time a member has to answer a call. One that does not is asked again on another connection, and accused if it
     * does not answer that either. It can rebut, for as long as the rebuttal timers of the others run.
     */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final ManagedServerChannel                channel;
    private final FirefliesGrpc.FirefliesBlockingStub client;
    private final FireflyMetrics                      metrics;
    private final Duration                            timeout;

    public FfClient(ManagedServerChannel channel, FireflyMetrics metrics) {
        this(channel, metrics, DEFAULT_TIMEOUT);
    }

    public FfClient(ManagedServerChannel channel, FireflyMetrics metrics, Duration timeout) {
        this.channel = channel;
        this.client = channel.wrap(FirefliesGrpc.newBlockingStub(channel));
        this.metrics = metrics;
        this.timeout = timeout;
    }

    public static CreateClientCommunications<Fireflies> getCreate(FireflyMetrics metrics) {
        return getCreate(metrics, DEFAULT_TIMEOUT);
    }

    public static CreateClientCommunications<Fireflies> getCreate(FireflyMetrics metrics, Duration timeout) {
        return (c) -> new FfClient(c, metrics, timeout);
    }

    @Override
    public void close() {
        channel.release();
    }

    @Override
    public void retire() {
        channel.retire();
    }

    @Override
    public Void enjoin(Join join) {
        channel.wrap(FirefliesGrpc.newFutureStub(channel))
               .withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS)
               .enjoin(join);
        return null;
    }

    @Override
    public Member getMember() {
        return channel.getMember();
    }

    @Override
    public Gossip gossip(SayWhat sw) {
        if (metrics != null) {
            var serializedSize = sw.getSerializedSize();
            metrics.recordOutboundBandwidth(serializedSize);
            metrics.recordOutboundGossipSize(serializedSize);
        }
        var result = timed().gossip(sw);
        if (metrics != null) {
            var serializedSize = result.getSerializedSize();
            metrics.recordInboundBandwidth(serializedSize);
            metrics.recordGossipResponseSize(serializedSize);
        }
        return result;
    }

    @Override
    public KERL_ keyEvents(KeyEventsAfter request) {
        var result = timed().keyEvents(request);
        if (metrics != null) {
            metrics.recordOutboundBandwidth(request.getSerializedSize());
            metrics.recordInboundBandwidth(result.getSerializedSize());
        }
        return result;
    }

    @Override
    public Estranged reconcile(Estranged request) {
        var result = timed().reconcile(request);
        if (metrics != null) {
            metrics.recordOutboundBandwidth(request.getSerializedSize());
            metrics.recordInboundBandwidth(result.getSerializedSize());
        }
        return result;
    }

    @Override
    public void rotated(Rotated notice) {
        timed().rotated(notice);
        if (metrics != null) {
            metrics.recordOutboundBandwidth(notice.getSerializedSize());
        }
    }

    @Override
    public ListenableFuture<Empty> ping(Ping ping, Duration timeout) {
        return channel.wrap(FirefliesGrpc.newFutureStub(channel))
                      .withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS)
                      .ping(ping);
    }

    @Override
    public String toString() {
        return String.format("->[%s]", channel.getMember());
    }

    @Override
    public void update(State state) {
        long start = metrics != null ? System.nanoTime() : 0;
        timed().update(state);
        if (metrics != null) {
            var serializedSize = state.getSerializedSize();
            metrics.recordOutboundBandwidth(serializedSize);
            metrics.recordOutboundUpdateSize(serializedSize);
            metrics.recordOutboundUpdateDuration(System.nanoTime() - start);
        }
    }

    /** A deadline runs from the time it is set, so each call takes its own */
    private FirefliesGrpc.FirefliesBlockingStub timed() {
        return client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }
}
