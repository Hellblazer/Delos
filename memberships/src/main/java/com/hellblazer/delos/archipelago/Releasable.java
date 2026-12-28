package com.hellblazer.delos.archipelago;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;
import io.grpc.ManagedChannel;

public interface Releasable {
    ManagedChannel getChannel();

    Digest getFrom();

    Member getMember();

    void release();

    /** The next one to borrow gets another connection. Those that have this one keep it until they release it */
    void retire();

    ManagedChannel shutdown();

    ManagedChannel shutdownNow();
}
