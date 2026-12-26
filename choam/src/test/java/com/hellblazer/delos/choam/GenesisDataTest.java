/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.StringValue;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Each founder makes the transactions of the genesis for itself, so they have to come out the same
 *
 * @author hal.hildebrand
 */
public class GenesisDataTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    @Test
    public void genesisTransactionsDependOnTheirContentOnly() {
        var messages = List.of(StringValue.of("a"), StringValue.of("b"), StringValue.of("a"));
        var transactions = CHOAM.toGenesisData(messages);
        assertEquals(transactions, CHOAM.toGenesisData(messages));
        assertEquals(3, transactions.stream().map(t -> CHOAM.hashOf(t, ALGO)).distinct().count());
        for (var algorithm : SignatureAlgorithm.values()) {
            var signature = CHOAM.toGenesisData(messages, ALGO, algorithm).getFirst().getSignature();
            assertEquals(algorithm.signatureCode(), signature.getCode());
            assertEquals(algorithm.signatureLength(), signature.getSignatures(0).size());
        }
    }
}
