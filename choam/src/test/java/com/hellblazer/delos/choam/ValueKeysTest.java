/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.proto.Join;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSKeyPair;
import com.hellblazer.delos.cryptography.bls.impl.TekuBLSProvider;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class ValueKeysTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    /** The same key each time for the member */
    static BLSKeyPair keyOf(Digest member) {
        return BLSKeyPair.generate(new Random(member.fold()), TekuBLSProvider.getInstance());
    }

    /** Name the key of the member in its join */
    static ViewMember.Builder name(ViewMember.Builder join) {
        return ValueKeys.name(join, keyOf(Digest.from(join.getId())).publicKey());
    }

    private static ViewMember.Builder join(String member) {
        return name(ViewMember.newBuilder().setId(ALGO.digest(member).toDigeste()));
    }

    @Test
    public void onlyAKeyThatItsMemberHasIsTaken() {
        var join = join("a");
        assertEquals(keyOf(ALGO.digest("a")).publicKey(), ValueKeys.of(join.build()));

        assertNull(ValueKeys.of(ViewMember.getDefaultInstance()), "no key");
        assertNull(ValueKeys.of(join.clone().clearValueKeyProof().build()), "no proof");
        assertNull(ValueKeys.of(join.clone().setValueKeyProof(join("b").getValueKeyProof()).build()), "of another key");
        assertNull(ValueKeys.of(join.clone().setValueKey(ByteString.copyFrom(new byte[48])).build()), "not a key");
    }

    @Test
    public void aSeatWithoutAKeyLeavesTheOthersTheirValues() {
        Digest a = ALGO.digest("a"), b = ALGO.digest("b");
        var view = Reconfigure.newBuilder()
                              .addJoins(Join.newBuilder().setMember(SignedViewMember.newBuilder().setVm(join("a"))))
                              .addJoins(Join.newBuilder()
                                            .setMember(SignedViewMember.newBuilder()
                                                                       .setVm(ViewMember.newBuilder()
                                                                                        .setId(b.toDigeste()))))
                              .build();
        var values = ValueKeys.values(view, ALGO.digest("block"), Map.of(a, (short) 1, b, (short) 0), a, keyOf(a),
                                      ALGO);
        assertEquals(values.proofLength(), values.prove(0, 1).length);
    }

    @Test
    public void aKeyIsRestoredOnlyWithItsSecret() {
        var join = join("a").build();
        var key = keyOf(ALGO.digest("a"));
        var secret = ByteString.copyFrom(key.secretKey().getScalar());
        assertArrayEquals(key.sign(new byte[] { 1 }).toBytes(),
                          ValueKeys.restore(join, secret).sign(new byte[] { 1 }).toBytes());
        assertThrows(IllegalStateException.class, () -> ValueKeys.restore(join, ByteString.EMPTY));
        assertThrows(IllegalStateException.class, () -> ValueKeys.restore(ViewMember.getDefaultInstance(), secret));
    }
}
