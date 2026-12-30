package com.hellblazer.delos.archipelago;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;
import io.grpc.ManagedChannel;

public interface Releasable {
    ManagedChannel getChannel();

    Digest getFrom();

    Member getMember();

    /** A call on the connection begins */
    void begins();

    /** The member has answered on the connection, or said that it won't */
    void hears();

    /**
     * A call on the connection is over
     *
     * @param inTime whether it was before its deadline
     */
    void ends(boolean inTime);

    void release();

    /** The next one to borrow gets another connection. Those that have this one keep it until they release it */
    void retire();

    ManagedChannel shutdown();

    ManagedChannel shutdownNow();
}
