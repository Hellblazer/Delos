/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.services.grpc.resolver;

import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.stereotomy.event.proto.Binding;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.stereotomy.services.grpc.StereotomyMetrics;
import com.hellblazer.delos.stereotomy.services.grpc.proto.ResolverGrpc;
import com.hellblazer.delos.stereotomy.services.grpc.proto.ResolverGrpc.ResolverBlockingStub;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 */
public class ResolverClient implements ResolverService {

    private final ManagedServerChannel channel;
    private final ResolverBlockingStub client;
    private final StereotomyMetrics    metrics;
    private final Duration             timeout;

    /** @param timeout - how long a call waits for its answer */
    public ResolverClient(ManagedServerChannel channel, Duration timeout, StereotomyMetrics metrics) {
        this.channel = channel;
        this.client = channel.wrap(ResolverGrpc.newBlockingStub(channel));
        this.metrics = metrics;
        this.timeout = timeout;
    }

    public static CreateClientCommunications<ResolverService> getCreate(Duration timeout, StereotomyMetrics metrics) {
        return (c) -> {
            return new ResolverClient(c, timeout, metrics);
        };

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
    public Optional<Binding> lookup(Ident prefix) {
        var start = metrics == null ? 0L : System.nanoTime();
        if (metrics != null) {
            metrics.recordOutboundBandwidth(prefix.getSerializedSize());
            metrics.recordOutboundLookupRequest(prefix.getSerializedSize());
        }
        var result = client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS).lookup(prefix);
        var serializedSize = result.getSerializedSize();
        if (metrics != null) {
            metrics.recordLookupClientDuration(System.nanoTime() - start);
            metrics.recordInboundBandwidth(serializedSize);
            metrics.recordInboundLookupResponse(serializedSize);
        }
        // the server gives an empty binding for one that it does not have
        return Optional.of(result).filter(b -> !b.equals(Binding.getDefaultInstance()));
    }
}
