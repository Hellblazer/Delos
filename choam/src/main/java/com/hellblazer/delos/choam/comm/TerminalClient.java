/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.comm;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.ChoamMetrics;
import com.hellblazer.delos.membership.Member;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 */
public class TerminalClient implements Terminal {
    /** The time a member has to answer a call. Without one, a member that never answers holds the caller for ever */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    private final ManagedServerChannel              channel;
    private final TerminalGrpc.TerminalBlockingStub client;
    private final TerminalGrpc.TerminalFutureStub   asyncClient;
    @SuppressWarnings("unused")
    private final ChoamMetrics                      metrics;
    private final Duration                          timeout;

    public TerminalClient(ManagedServerChannel channel, ChoamMetrics metrics) {
        this(channel, metrics, DEFAULT_TIMEOUT);
    }

    public TerminalClient(ManagedServerChannel channel, ChoamMetrics metrics, Duration timeout) {
        this.channel = channel;
        this.client = channel.wrap(TerminalGrpc.newBlockingStub(channel));
        this.asyncClient = channel.wrap(TerminalGrpc.newFutureStub(channel));
        this.metrics = metrics;
        this.timeout = timeout;
    }

    public static CreateClientCommunications<Terminal> getCreate(ChoamMetrics metrics) {
        return getCreate(metrics, DEFAULT_TIMEOUT);
    }

    public static CreateClientCommunications<Terminal> getCreate(ChoamMetrics metrics, Duration timeout) {
        return (c) -> new TerminalClient(c, metrics, timeout);
    }

    @Override
    public void close() {
        channel.release();
    }

    @Override
    public CheckpointSegments fetch(CheckpointReplication request) {
        return timed().fetch(request);
    }

    @Override
    public Blocks fetchBlocks(BlockReplication replication) {
        return timed().fetchBlocks(replication);
    }

    @Override
    public Blocks fetchViewChain(BlockReplication replication) {
        return timed().fetchViewChain(replication);
    }

    @Override
    public FoundingAnswer found(FoundingQuery query) {
        return timed().found(query);
    }

    @Override
    public Member getMember() {
        return channel.getMember();
    }

    @Override
    public ListenableFuture<Empty> join(SignedViewMember vm) {
        return asyncClient.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS).join(vm);
    }

    public void release() {
        close();
    }

    @Override
    public Initial sync(Synchronize sync) {
        return timed().sync(sync);
    }

    /** A deadline runs from the time it is set, so each call takes its own */
    private TerminalGrpc.TerminalBlockingStub timed() {
        return client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }
}
