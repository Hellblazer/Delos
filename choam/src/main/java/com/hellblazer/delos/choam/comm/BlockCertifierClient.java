/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.comm;

import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.choam.proto.BlockCertifierGrpc;
import com.hellblazer.delos.choam.proto.BlockCertifierGrpc.BlockCertifierBlockingStub;
import com.hellblazer.delos.choam.proto.Uncertified;
import com.hellblazer.delos.choam.proto.Validations;
import com.hellblazer.delos.membership.Member;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * @author hal.hildebrand
 */
public class BlockCertifierClient implements BlockCertifier {
    private final ManagedServerChannel       channel;
    private final BlockCertifierBlockingStub client;
    private final Duration                   timeout;

    public BlockCertifierClient(ManagedServerChannel channel, Duration timeout) {
        this.channel = channel;
        this.timeout = timeout;
        this.client = channel.wrap(BlockCertifierGrpc.newBlockingStub(channel));
    }

    public static CreateClientCommunications<BlockCertifier> getCreate(Duration timeout) {
        return c -> new BlockCertifierClient(c, timeout);
    }

    @Override
    public void certify(Validations signatures) {
        timed().certify(signatures);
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
    public Validations lacking(Uncertified blocks) {
        return timed().lacking(blocks);
    }

    /** A deadline runs from the time it is set, so each call takes its own */
    private BlockCertifierBlockingStub timed() {
        return client.withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }
}
