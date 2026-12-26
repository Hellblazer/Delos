/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.proto.Assemble;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.Member;
import org.slf4j.Logger;

import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Synchronizer committee implementation for CHOAM synchronization protocol
 *
 * @author hal.hildebrand
 */
public class CommitteeSynchronizer implements Committee {
    private final CHOAM                   choam;
    private final Logger                  log;
    private final Map<Member, Verifier>   validators;
    private final int                     seats;
    private final Supplier<Committee>     client;

    /**
     * @param seats the number of seats of the committee, with a key or without
     */
    public CommitteeSynchronizer(CHOAM choam, Map<Member, Verifier> validators, int seats, Logger log) {
        this(choam, validators, seats, log, null);
    }

    /**
     * @param seats  - the number of seats of the committee, with a key or without
     * @param client - what takes the submissions of this member, and its part when the next committee is being
     *               assembled. Null if there is none yet
     */
    public CommitteeSynchronizer(CHOAM choam, Map<Member, Verifier> validators, int seats, Logger log,
                                 Supplier<Committee> client) {
        this.choam = choam;
        this.validators = validators;
        this.seats = seats;
        this.log = log;
        this.client = client;
    }

    @Override
    public void accept(HashedCertifiedBlock next) {
        choam.process();
    }

    @Override
    public void assemble(Assemble assemble) {
        if (client != null) {
            client.get().assemble(assemble);
        }
    }

    @Override
    public void complete() {
    }

    @Override
    public boolean isMember() {
        return false;
    }

    @Override
    public Logger log() {
        return log;
    }

    @Override
    public void nextView(Digest diadem, Context<Member> pendingView) {
        log.info("Acquiring new view, size: {} on: {}", pendingView.size(), params().member().getId());
        params().context().setContext(pendingView);
        choam.addPendingView(diadem, pendingView);
    }

    @Override
    public Parameters params() {
        return choam.params();
    }

    @Override
    public SubmitResult submitTxn(Transaction transaction, Set<Digest> refusedBy) {
        return client == null ? Committee.super.submitTxn(transaction, refusedBy)
                              : client.get().submitTxn(transaction, refusedBy);
    }

    @Override
    public boolean validate(HashedCertifiedBlock hb) {
        return validate(hb, validators, seats);  // Calls Committee default method (no recursion: different signature)
    }
}
