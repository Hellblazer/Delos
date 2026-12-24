/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.proto.Certification;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.MockMember;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Anyone can add certifications to a block that they pass on. What they add must not cost a genuine one its count.
 *
 * @author hal.hildebrand
 */
public class BatchVerificationHelperTest {
    private static final byte[] MESSAGE   = "header".getBytes();
    private static final int    WITNESSES = 4;

    private final List<Member>          members    = new ArrayList<>();
    private final List<KeyPair>         keys       = new ArrayList<>();
    private final Map<Member, Verifier> validators = new HashMap<>();
    private final BatchVerificationHelper helper   = new BatchVerificationHelper();

    @Test
    public void countsGenuineListedAfterGarbage() {
        assertEquals(WITNESSES, verify(listed(i -> signed(i, "another header"), this::genuine)));
    }

    @Test
    public void countsGenuineListedAfterMalformed() {
        var certifications = listed(i -> genuine(i).toBuilder().setSignature(Sig.newBuilder().setCode(99)).build(),
                                    i -> genuine(i).toBuilder().clearSignature().build(), this::genuine);
        certifications.addFirst(genuine(0).toBuilder().setId(Digeste.newBuilder().setType(99)).build());
        assertEquals(WITNESSES, verify(certifications));
    }

    @Test
    public void countsAWitnessOnce() {
        assertEquals(1, verify(List.of(genuine(0), genuine(0), genuine(0), genuine(0))));
        assertEquals(WITNESSES, verify(listed(this::genuine, i -> signed(i, "another header"), this::genuine)));
    }

    /** Each attempt costs a verification, so there is an end to them */
    @Test
    public void boundsTheAttemptsForAWitness() {
        var certifications = new ArrayList<Certification>();
        for (int n = 0; n < 100; n++) {
            var other = "header " + n;
            certifications.addAll(listed(i -> signed(i, other)));
        }
        assertEquals(0, verify(certifications));
        assertTrue(helper.getIndividualVerifications() <= WITNESSES * 3,
                   "verified: " + helper.getIndividualVerifications());
    }

    @BeforeEach
    public void committee() {
        for (int i = 0; i < WITNESSES; i++) {
            var member = new MockMember(DigestAlgorithm.DEFAULT.digest("member " + i));
            var pair = SignatureAlgorithm.ED_25519.generateKeyPair();
            members.add(member);
            keys.add(pair);
            validators.put(member, new DefaultVerifier(pair.getPublic()));
        }
    }

    private Certification genuine(int i) {
        return signed(i, "header");
    }

    private Certification signed(int i, String message) {
        return Certification.newBuilder()
                            .setId(members.get(i).getId().toDigeste())
                            .setSignature(new SignerImpl(keys.get(i).getPrivate(), ULong.MIN).sign(message).toSig())
                            .build();
    }

    @SafeVarargs
    private static List<Certification> listed(IntFunction<Certification>... rounds) {
        var certifications = new ArrayList<Certification>();
        for (var round : rounds) {
            for (int i = 0; i < WITNESSES; i++) {
                certifications.add(round.apply(i));
            }
        }
        return certifications;
    }

    private int verify(List<Certification> certifications) {
        return helper.verifyCertifications(MESSAGE, certifications, validators, DigestAlgorithm.DEFAULT.getOrigin());
    }
}
