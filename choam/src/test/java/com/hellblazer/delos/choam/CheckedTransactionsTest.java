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
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.test.proto.ByteMessage;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class CheckedTransactionsTest {
    private final AtomicInteger checks = new AtomicInteger();
    private       Signer        signer;
    private       Verifier      source;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var keys = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        signer = new Signer.SignerImpl(keys.getPrivate(), ULong.MIN);
        source = new Verifier.DefaultVerifier(keys.getPublic()) {
            @Override
            public boolean verify(JohnHancock signature, InputStream message) {
                checks.incrementAndGet();
                return super.verify(signature, message);
            }
        };
    }

    @Test
    public void aGoodOneIsCheckedOnce() {
        var checked = new CheckedTransactions(DigestAlgorithm.DEFAULT);
        var transaction = transaction(1);
        assertTrue(checked.isSigned(transaction, source));
        assertTrue(checked.isSigned(transaction, source));
        assertEquals(1, checks.get());
    }

    /** It has the hash of the good one, and the members that have not seen that one refuse it */
    @Test
    public void anotherSignatureIsChecked() {
        var checked = new CheckedTransactions(DigestAlgorithm.DEFAULT);
        var good = transaction(1);
        assertTrue(checked.isSigned(good, source));

        var altered = good.toBuilder().setSignature(transaction(2).getSignature()).build();
        assertEquals(CHOAM.hashOf(good, DigestAlgorithm.DEFAULT), CHOAM.hashOf(altered, DigestAlgorithm.DEFAULT));
        assertFalse(checked.isSigned(altered, source));
        assertFalse(checked.isSigned(altered, source), "a bad one was remembered");
    }

    @Test
    public void whatIsRememberedIsBounded() {
        var checked = new CheckedTransactions(DigestAlgorithm.DEFAULT, 2);
        for (int i = 1; i <= 3; i++) {
            assertTrue(checked.isSigned(transaction(i), source));
        }
        assertTrue(checked.isSigned(transaction(3), source));
        assertEquals(3, checks.get());
        assertTrue(checked.isSigned(transaction(1), source));
        assertEquals(4, checks.get());
    }

    private Transaction transaction(int nonce) {
        return Session.transactionOf(DigestAlgorithm.DEFAULT.getOrigin(), nonce, DigestAlgorithm.DEFAULT.getOrigin(),
                                     ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("test")).build(),
                                     signer);
    }
}
