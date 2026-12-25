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
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;
import org.joou.ULong;
import org.slf4j.Logger;

/**
 * What a member has in place of a committee until it has applied the genesis. It takes one block: the genesis that this
 * member has found to be that of its group. The founders form that, see
 * {@link com.hellblazer.delos.choam.GenesisExchange}.
 *
 * @author hal.hildebrand
 */
public class GenesisFormation implements Committee {
    private final    CHOAM                choam;
    private final    Logger               log;
    private volatile HashedCertifiedBlock genesis;

    /** @param genesis the genesis of the group, or null if this member is joining and has not found it yet */
    public GenesisFormation(CHOAM choam, HashedCertifiedBlock genesis, Logger log) {
        this.choam = choam;
        this.genesis = genesis;
        this.log = log;
    }

    @Override
    public void accept(HashedCertifiedBlock hb) {
        assert hb.height().equals(ULong.valueOf(0));
        choam.acceptGenesis(hb);
    }

    @Override
    public void complete() {
    }

    /** The genesis this member goes on from, or null if it has not found it yet */
    public HashedCertifiedBlock genesis() {
        return genesis;
    }

    /** The members have elected this genesis */
    public void elected(HashedCertifiedBlock genesis) {
        this.genesis = genesis;
    }

    /** Whether this member is a founder of the group */
    @Override
    public boolean isMember() {
        return choam.params().isFounder();
    }

    @Override
    public Logger log() {
        return log;
    }

    @Override
    public void nextView(Digest diadem, Context<Member> pendingView) {
        choam.params().context().setContext(pendingView);
        choam.addPendingView(diadem, pendingView);
    }

    @Override
    public Parameters params() {
        return choam.params();
    }

    /** Apply the genesis */
    @Override
    public void regenerate() {
        choam.blockProcessor().start();
    }

    /** Any other block of the same height is a forgery, or it is of another group */
    @Override
    public boolean validate(HashedCertifiedBlock hb) {
        var expected = genesis;
        if (expected == null || !expected.hash.equals(hb.hash)) {
            log.warn("Not the genesis: {} of this group: {} on: {}", hb.hash, expected == null ? null : expected.hash,
                     params().member().getId());
            return false;
        }
        return HashedBlock.hasOwnBody(hb.block, params().digestAlgorithm());
    }
}
