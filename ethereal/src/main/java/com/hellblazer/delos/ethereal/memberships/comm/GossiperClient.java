/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.memberships.comm;

import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.ethereal.proto.ContextUpdate;
import com.hellblazer.delos.ethereal.proto.EpochAnswer;
import com.hellblazer.delos.ethereal.proto.EpochAsked;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.GossiperGrpc;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.Member;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 */
public class GossiperClient implements Gossiper {
    /** The time a member has to answer a call. Without one, a member that never answers stops the gossip of the caller */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    private final ManagedServerChannel              channel;
    private final GossiperGrpc.GossiperBlockingStub client;
    private final EtherealMetrics                   metrics;
    private final Duration                          timeout;

    public GossiperClient(ManagedServerChannel channel, EtherealMetrics metrics) {
        this(channel, metrics, DEFAULT_TIMEOUT);
    }

    public GossiperClient(ManagedServerChannel channel, EtherealMetrics metrics, Duration timeout) {
        this.channel = channel;
        this.client = channel.wrap(GossiperGrpc.newBlockingStub(channel));
        this.metrics = metrics;
        this.timeout = timeout;
    }

    public static CreateClientCommunications<Gossiper> getCreate(EtherealMetrics metrics) {
        return getCreate(metrics, DEFAULT_TIMEOUT);
    }

    public static CreateClientCommunications<Gossiper> getCreate(EtherealMetrics metrics, Duration timeout) {
        return (c) -> new GossiperClient(c, metrics, timeout);
    }

    @Override
    public void close() {
        channel.release();
    }

    @Override
    public Member getMember() {
        return channel.getMember();
    }

    @Override
    public Update gossip(Gossip request) {
        long start = System.nanoTime();
        if (metrics != null) {
            metrics.recordOutboundGossipSize(request.getSerializedSize());
            metrics.recordOutboundBandwidth(request.getSerializedSize());
        }
        var messages = timed().gossip(request);
        var serializedSize = messages.getSerializedSize();
        if (metrics != null) {
            metrics.recordOutboundGossipDuration(System.nanoTime() - start);
            metrics.recordInboundBandwidth(serializedSize);
            metrics.recordGossipResponseSize(serializedSize);
        }
        return messages;
    }

    @Override
    public EpochAnswer ordered(EpochAsked asked) {
        if (metrics != null) {
            metrics.recordOutboundBandwidth(asked.getSerializedSize());
        }
        var answer = timed().ordered(asked);
        if (metrics != null) {
            metrics.recordInboundBandwidth(answer.getSerializedSize());
        }
        return answer;
    }

    public void start() {
    }

    @Override
    public String toString() {
        return String.format("->[%s]", channel.getMember());
    }

    @Override
    public void update(ContextUpdate request) {
        long start = System.nanoTime();
        if (metrics != null) {
            metrics.recordOutboundUpdateSize(request.getSerializedSize());
            metrics.recordOutboundBandwidth(request.getSerializedSize());
        }
        timed().update(request);
        if (metrics != null) {
            metrics.recordOutboundUpdateDuration(System.nanoTime() - start);
        }
    }

    /** A deadline runs from the time it is set, so each call takes its own */
    private GossiperGrpc.GossiperBlockingStub timed() {
        return client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }
}
