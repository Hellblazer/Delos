/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.support.Bootstrapper.SynchronizedState;
import org.joou.ULong;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * One attempt of a node without state to join the chain of the members: elect a block to join from, fetch the state and
 * the chain up to it, and find the certifications of that chain.
 *
 * @author hal.hildebrand
 */
public class JoinAttempt {
    private final Parameters                                params;
    private final BlockStore                                store;
    private final CommonCommunications<Terminal, Concierge> comms;
    private final ScheduledExecutorService                  scheduler;
    private final Function<Reconfigure, Committee>          committees;
    private final AnchorElection                            election;
    private final Consumer<HashedCertifiedBlock>            onElected;
    private       HashedCertifiedBlock                      anchor;
    private       Bootstrapper                              bootstrapper;
    private       ChainCertifier                            certifier;
    private       boolean                                   abandoned = false;

    /**
     * @param onElected told of the block elected to join from
     */
    public JoinAttempt(Parameters params, BlockStore store, CommonCommunications<Terminal, Concierge> comms,
                       ScheduledExecutorService scheduler, Function<Reconfigure, Committee> committees,
                       Consumer<HashedCertifiedBlock> onElected) {
        this.params = params;
        this.store = store;
        this.comms = comms;
        this.scheduler = scheduler;
        this.committees = committees;
        this.onElected = onElected;
        var genesis = store.getCertifiedBlock(ULong.valueOf(0));
        election = new AnchorElection(
        genesis == null ? null : new HashedCertifiedBlock(params.digestAlgorithm(), genesis), params, comms, scheduler);
    }

    public CompletableFuture<SynchronizedState> join() {
        return election.elect().thenCompose(this::joinFrom);
    }

    /**
     * @return the block elected to join from, or null if there is none yet
     */
    public synchronized HashedCertifiedBlock anchor() {
        return anchor;
    }

    /**
     * End the attempt, and discard what it put into the store above the block the node has applied
     *
     * @param applied the height of the node's head, or null if it has applied nothing
     */
    public synchronized void abandon(ULong applied) {
        abandoned = true;
        election.cancel();
        if (bootstrapper != null) {
            certifier.cancel();
            bootstrapper.abandon(applied);
            store.setJoining(false);
        }
    }

    private synchronized CompletableFuture<SynchronizedState> joinFrom(HashedCertifiedBlock elected) {
        if (abandoned) {
            return CompletableFuture.failedFuture(new CancellationException("Join abandoned"));
        }
        anchor = elected;
        onElected.accept(elected);
        store.setJoining(true);
        certifier = new ChainCertifier(anchor, params, store, comms, scheduler, committees);
        bootstrapper = new Bootstrapper(anchor, params, store, comms, scheduler);
        return bootstrapper.synchronize().thenCompose(certifier::certify).thenApply(this::joined);
    }

    /** All that was fetched is validated, and none of it is applied yet */
    private synchronized SynchronizedState joined(SynchronizedState state) {
        if (abandoned) {
            throw new CancellationException("Join abandoned");
        }
        store.setJoining(false);
        return state;
    }
}
