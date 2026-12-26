/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author hal.hildebrand
 */
public class FoundingTest {

    /** Nobody could be sent the genesis, and the founders would find that out only once they had certified it */
    @Test
    public void genesisDataThatNoGenesisBlockTakesIsRefused() {
        var transaction = Transaction.newBuilder().setContent(ByteString.copyFrom(new byte[64 * 1024])).build();
        assertNotNull(Founding.settings(DigestAlgorithm.DEFAULT, 10, Collections.nCopies(11, transaction)));
        assertThrows(IllegalArgumentException.class,
                     () -> Founding.settings(DigestAlgorithm.DEFAULT, 10, Collections.nCopies(12, transaction)));
    }
}
