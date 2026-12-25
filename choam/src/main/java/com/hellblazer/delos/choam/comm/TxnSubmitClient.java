/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.comm;

import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.proto.TransactionSubmissionGrpc;
import com.hellblazer.delos.choam.proto.TransactionSubmissionGrpc.TransactionSubmissionBlockingStub;
import com.hellblazer.delos.choam.support.ChoamMetrics;
import com.hellblazer.delos.membership.Member;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 */
public class TxnSubmitClient implements TxnSubmission {

    /** The time a member has to answer. Without one, a member that never answers holds the sender for ever */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    private final ManagedServerChannel              channel;
    private final TransactionSubmissionBlockingStub client;
    private final Duration                          timeout;

    public TxnSubmitClient(ManagedServerChannel channel, ChoamMetrics metrics) {
        this(channel, metrics, DEFAULT_TIMEOUT);
    }

    public TxnSubmitClient(ManagedServerChannel channel, ChoamMetrics metrics, Duration timeout) {
        this.channel = channel;
        this.timeout = timeout;
        this.client = channel.wrap(TransactionSubmissionGrpc.newBlockingStub(channel));
    }

    public static CreateClientCommunications<TxnSubmission> getCreate(ChoamMetrics metrics) {
        return getCreate(metrics, DEFAULT_TIMEOUT);
    }

    public static CreateClientCommunications<TxnSubmission> getCreate(ChoamMetrics metrics, Duration timeout) {
        return (c) -> new TxnSubmitClient(c, metrics, timeout);
    }

    @Override
    public void close() {
        channel.release();
    }

    @Override
    public Member getMember() {
        return channel.getMember();
    }

    public void release() {
        close();
    }

    /** A call that ends without an answer, as at the end of its time, does not say whether the member took the transaction */
    @Override
    public SubmitResult submit(Transaction request) {
        return client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS).submit(request);
    }
}
