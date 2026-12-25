/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth.grpc.reconciliation;

import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.services.grpc.StereotomyMetrics;
import com.hellblazer.delos.thoth.proto.Holdings;
import com.hellblazer.delos.thoth.proto.ReconciliationGrpc;
import com.hellblazer.delos.thoth.proto.Update;
import com.hellblazer.delos.thoth.proto.Updating;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 */
public class ReconciliationClient implements ReconciliationService {
    private final ManagedServerChannel                          channel;
    private final ReconciliationGrpc.ReconciliationBlockingStub client;
    @SuppressWarnings("unused")
    private final Digeste                                       context;
    private final Duration                                      deadline;
    @SuppressWarnings("unused")
    private final StereotomyMetrics                             metrics;

    public ReconciliationClient(Digest context, ManagedServerChannel channel, Duration deadline,
                                StereotomyMetrics metrics) {
        this.context = context.toDigeste();
        this.deadline = deadline;
        this.channel = channel;
        this.client = channel.wrap(ReconciliationGrpc.newBlockingStub(channel));
        this.metrics = metrics;
    }

    public static CreateClientCommunications<ReconciliationService> getCreate(Digest context,
                                                                              Duration deadline,
                                                                              StereotomyMetrics metrics) {
        return (c) -> {
            return new ReconciliationClient(context, c, deadline, metrics);
        };
    }

    public static ReconciliationService getLocalLoopback(Reconciliation service, SigningMember member) {
        return new ReconciliationService() {

            @Override
            public void close() throws IOException {
            }

            @Override
            public Member getMember() {
                return member;
            }

            @Override
            public Update reconcile(Holdings holdings) {
                return Update.getDefaultInstance();
            }

            @Override
            public Empty update(Updating update) {
                return Empty.getDefaultInstance();
            }
        };
    }

    @Override
    public void close() throws IOException {
        channel.release();
    }

    @Override
    public Member getMember() {
        return channel.getMember();
    }

    @Override
    public Update reconcile(Holdings holdings) {
        return client.withDeadlineAfter(deadline.toNanos(), TimeUnit.NANOSECONDS).reconcile(holdings);
    }

    @Override
    public Empty update(Updating update) {
        return client.withDeadlineAfter(deadline.toNanos(), TimeUnit.NANOSECONDS).update(update);
    }
}
