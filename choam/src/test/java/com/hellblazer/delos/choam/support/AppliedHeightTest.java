/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * @author hal.hildebrand
 */
public class AppliedHeightTest {
    private HashedCertifiedBlock head;
    private long                 now    = Long.MAX_VALUE - 1; // the clock may run over
    private final AppliedHeight  height = new AppliedHeight(() -> head, () -> now);

    @Test
    public void aNodeWithoutBlocksNeedsAll() {
        assertNull(height.get());
        head = new HashedCertifiedBlock.NullBlock(DigestAlgorithm.DEFAULT);
        assertNull(height.get());
    }

    /** The others would have nothing of it to pass on to a member that is behind */
    @Test
    public void takesTheLastBlockAgainWhenThereIsNoOther() {
        head = block(7);
        assertEquals(7L, height.get());
        now += AppliedHeight.QUIET.toNanos() - 1;
        assertEquals(7L, height.get());
        now++;
        assertEquals(6L, height.get());
        head = block(8);
        assertEquals(8L, height.get());
    }

    @Test
    public void takesTheGenesisAgain() {
        head = block(0);
        assertEquals(0L, height.get());
        now += AppliedHeight.QUIET.toNanos();
        assertNull(height.get());
    }

    private static HashedCertifiedBlock block(long height) {
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                              .setBlock(Block.newBuilder()
                                                                                             .setHeader(
                                                                                             Header.newBuilder()
                                                                                                   .setHeight(height)))
                                                                              .build());
    }
}
