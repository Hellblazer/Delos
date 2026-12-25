/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.leyden.comm.binding;

import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.leyden.proto.BinderGrpc;
import com.hellblazer.delos.leyden.proto.Binding;
import com.hellblazer.delos.leyden.proto.Bound;
import com.hellblazer.delos.leyden.proto.Key;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 **/
public class Bind implements BinderClient {
    private final ManagedServerChannel          channel;
    private final BinderMetrics                 metrics;
    private final BinderGrpc.BinderBlockingStub client;
    private final Duration                      timeout;

    /**
     * @param timeout how long the member may take to answer a call
     */
    public Bind(ManagedServerChannel channel, BinderMetrics metrics, Duration timeout) {
        this.channel = channel;
        this.metrics = metrics;
        this.timeout = timeout;
        this.client = channel.wrap(BinderGrpc.newBlockingStub(channel));
    }

    public static BinderClient getCreate(ManagedServerChannel c, BinderMetrics binderMetrics, Duration timeout) {
        return new Bind(c, binderMetrics, timeout);
    }

    public static BinderClient getLocalLoopback(BinderService service, SigningMember member) {
        return new BinderClient() {
            @Override
            public void bind(Binding binding) {
                service.bind(binding, member.getId());
            }

            @Override
            public void close() throws IOException {
                // no op
            }

            @Override
            public Bound get(Key key) {
                return service.get(key, member.getId());
            }

            @Override
            public Member getMember() {
                return member;
            }

            @Override
            public void unbind(Key key) {
                service.unbind(key, member.getId());
            }
        };
    }

    @Override
    public void bind(Binding binding) {
        client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS).bind(binding);
    }

    @Override
    public void close() throws IOException {
        channel.release();
    }

    @Override
    public Bound get(Key key) {
        return client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS).get(key);
    }

    @Override
    public Member getMember() {
        return channel.getMember();
    }

    @Override
    public void unbind(Key key) {
        client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS).unbind(key);
    }
}
