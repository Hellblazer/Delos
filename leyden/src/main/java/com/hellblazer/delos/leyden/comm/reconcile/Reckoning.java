/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.leyden.comm.reconcile;

import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.leyden.proto.Intervals;
import com.hellblazer.delos.leyden.proto.ReconciliationGrpc;
import com.hellblazer.delos.leyden.proto.Update;
import com.hellblazer.delos.leyden.proto.Updating;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 **/
public class Reckoning implements ReconciliationClient {
    private final ManagedServerChannel                          channel;
    private final ReconciliationGrpc.ReconciliationBlockingStub client;
    private final Member                                        member;
    private final Duration                                      timeout;

    /**
     * @param timeout how long the member may take to answer a call
     */
    public Reckoning(ManagedServerChannel channel, Member member, ReconciliationMetrics metrics, Duration timeout) {
        this.channel = channel;
        this.client = channel.wrap(ReconciliationGrpc.newBlockingStub(channel));
        this.member = member;
        this.timeout = timeout;
    }

    public static ReconciliationClient getCreate(ManagedServerChannel channel, ReconciliationMetrics metrics,
                                                 Duration timeout) {
        return new Reckoning(channel, channel.getMember(), metrics, timeout);
    }

    public static ReconciliationClient getLocalLoopback(ReconciliationService service, SigningMember member) {
        return new ReconciliationClient() {
            @Override
            public void close() throws IOException {

            }

            @Override
            public Member getMember() {
                return member;
            }

            @Override
            public Update reconcile(Intervals intervals) {
                return Update.getDefaultInstance();
            }

            @Override
            public void update(Updating updating) {
                // noop
            }
        };
    }

    @Override
    public void close() throws IOException {
        channel.release();
    }

    @Override
    public Member getMember() {
        return member;
    }

    @Override
    public Update reconcile(Intervals intervals) {
        return client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS).reconcile(intervals);
    }

    @Override
    public void update(Updating updating) {
        client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS).update(updating);
    }
}
