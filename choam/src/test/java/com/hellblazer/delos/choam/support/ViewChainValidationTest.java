/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.proto.Certification;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.membership.MockMember;
import org.joou.ULong;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.h2.mvstore.MVStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A view chain is valid only if every view block names the one below it by hash, down to the genesis block.
 *
 * @author hal.hildebrand
 */
public class ViewChainValidationTest {
    /* The genesis block and each view block above it, lowest first */
    private final List<HashedCertifiedBlock> views = new ArrayList<>();
    private       BlockStore                 built;

    @BeforeEach
    public void before() {
        built = store();
        var chain = new TestChain(built);
        chain.genesis();
        views.add(chain.getGenesis());
        for (var i = 0; i < 3; i++) {
            chain.userBlocks(2).viewChange();
            views.add(chain.getLastBlock());
        }
    }

    @Test
    public void acceptsAChainToGenesis() {
        var store = holding(views);
        assertDoesNotThrow(() -> store.validateViewChain(views.getLast().height()));
        assertDoesNotThrow(() -> store.validateViewChain(views.getFirst().height()));
    }

    @Test
    public void rejectsAChainWithAMissingLink() {
        var store = holding(List.of(views.get(0), views.get(1), views.get(3)));

        assertThrows(IllegalStateException.class, () -> store.validateViewChain(views.getLast().height()));
    }

    @Test
    public void rejectsAChainWithoutItsGenesis() {
        var store = holding(views.subList(1, views.size()));

        assertThrows(IllegalStateException.class, () -> store.validateViewChain(views.getLast().height()));
    }

    @Test
    public void rejectsAChainWhichEndsOnAnotherGenesis() {
        var genuine = views.getFirst();
        var header = genuine.block.getHeader().toBuilder().setBodyHash(DigestAlgorithm.DEFAULT.getOrigin().toDigeste());
        var forged = new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, genuine.certifiedBlock.toBuilder()
                                                                                             .setBlock(genuine.block.toBuilder()
                                                                                                                    .setHeader(header))
                                                                                             .build());
        var held = new ArrayList<>(views);
        held.set(0, forged);
        var store = holding(held);

        assertThrows(IllegalStateException.class, () -> store.validateViewChain(views.getLast().height()));
    }

    private BlockStore holding(List<HashedCertifiedBlock> blocks) {
        var store = store();
        blocks.forEach(store::put);
        return store;
    }

    private BlockStore store() {
        return new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
    }
}
