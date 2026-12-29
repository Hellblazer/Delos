/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.services.grpc.kerl;

import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.stereotomy.services.grpc.StereotomyMetrics;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KERLServiceGrpc;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 */
public class KERLClient extends CommonKERLClient implements KERLService {

    private final ManagedServerChannel channel;
    private final Duration             timeout;

    /** @param timeout - how long a call waits for its answer */
    public KERLClient(ManagedServerChannel channel, Duration timeout, StereotomyMetrics metrics) {
        super(channel.wrap(KERLServiceGrpc.newBlockingStub(channel)), metrics);
        this.channel = channel;
        this.timeout = timeout;
    }

    public static CreateClientCommunications<KERLService> getCreate(Duration timeout, StereotomyMetrics metrics) {
        return (c) -> {
            return new KERLClient(c, timeout, metrics);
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
    protected KERLServiceGrpc.KERLServiceBlockingStub client() {
        return client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }
}
