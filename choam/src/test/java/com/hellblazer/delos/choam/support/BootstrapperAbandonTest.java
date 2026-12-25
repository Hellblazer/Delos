/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.SigningMember;
import org.h2.mvstore.MVStore;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/**
 * Abandoning an attempt removes what it put into the store, except at heights the node has applied since.
 *
 * @author hal.hildebrand
 */
public class BootstrapperAbandonTest {

    @Test
    public void keepsWhatTheNodeHasApplied() {
        var source = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var chain = new TestChain(source);
        chain.genesis().userBlocks(5);
        var anchor = chain.getLastBlock();
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());

        var attempt = attempt(anchor, store);
        store.put(anchor); // the node applies the block at that height while the attempt runs
        attempt.abandon(anchor.height());

        assertNotNull(store.getCertifiedBlock(anchor.height()), "an applied block is not discarded");
    }

    @Test
    public void discardsWhatIsAboveTheAppliedHead() {
        var source = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var chain = new TestChain(source);
        chain.genesis().userBlocks(5);
        var anchor = chain.getLastBlock();
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());

        attempt(anchor, store).abandon(anchor.height().subtract(1));
        assertNull(store.getCertifiedBlock(anchor.height()));

        attempt(anchor, store).abandon(null);
        assertNull(store.getCertifiedBlock(anchor.height()), "a node which has applied nothing keeps nothing");
    }

    private Bootstrapper attempt(HashedCertifiedBlock anchor, BlockStore store) {
        var params = Parameters.newBuilder()
                               .build(RuntimeParameters.newBuilder()
                                                       .setMember(mock(SigningMember.class))
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        return new Bootstrapper(anchor, params, store, null, mock(ScheduledExecutorService.class));
    }
}
