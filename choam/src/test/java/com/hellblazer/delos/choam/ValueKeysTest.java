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
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSKeyPair;
import com.hellblazer.delos.cryptography.bls.impl.TekuBLSProvider;
import com.hellblazer.delos.ethereal.LevelValues;
import com.hellblazer.delos.ethereal.Unit;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * @author hal.hildebrand
 */
public class ValueKeysTest {
    private static final DigestAlgorithm    ALGO   = DigestAlgorithm.DEFAULT;
    private static final Map<Digest, Short> ROSTER = Map.of(ALGO.digest("a"), (short) 1, ALGO.digest("b"), (short) 0);

    private static       int                blocks;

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

    private static LevelValues valuesOf(String member, Reconfigure view, String draw) {
        // Of another block each time, as for one with other transactions before it
        var block = Block.newBuilder()
                         .setHeader(Header.newBuilder().setHeight(blocks++))
                         .setReconfigure(view.toBuilder().setDraw(ALGO.digest(draw).toDigeste()));
        return ValueKeys.values(new HashedBlock(ALGO, block.build()), ROSTER, ALGO.digest(member),
                                keyOf(ALGO.digest(member)), ALGO);
    }

    private static Reconfigure view(ViewMember.Builder... joins) {
        var view = Reconfigure.newBuilder();
        for (var join : joins) {
            view.addJoins(Join.newBuilder().setMember(SignedViewMember.newBuilder().setVm(join)));
        }
        return view.build();
    }

    private static Unit unit(String member, byte[] proof) {
        var unit = mock(Unit.class);
        when(unit.creator()).thenReturn(ROSTER.get(ALGO.digest(member)));
        when(unit.epoch()).thenReturn(3);
        when(unit.level()).thenReturn(5);
        when(unit.salt()).thenReturn(proof);
        when(unit.hash()).thenReturn(ALGO.digest(proof));
        return unit;
    }

    @Test
    public void theMembersOfAViewGetEachOthersValues() {
        var view = view(join("a"), join("b"));
        var proof = valuesOf("a", view, "draw").prove(3, 5);
        var value = valuesOf("b", view, "draw").value(unit("a", proof));
        assertNotNull(value);
        assertEquals(value, valuesOf("a", view, "draw").value(unit("a", proof)));

        assertNull(valuesOf("b", view, "draw").value(unit("b", proof)), "of another member");
        assertNull(valuesOf("b", view, "another draw").value(unit("a", proof)), "of another view");
    }

    @Test
    public void aSeatWithoutAKeyLeavesTheOthersTheirValues() {
        var view = view(join("a"), ViewMember.newBuilder().setId(ALGO.digest("b").toDigeste()));
        var values = valuesOf("a", view, "draw");
        assertNotNull(values.value(unit("a", values.prove(3, 5))));
        assertNull(values.value(unit("b", valuesOf("b", view, "draw").prove(3, 5))));
    }

    @Test
    public void aKeyIsRestoredOnlyWithItsSecret() {
        var join = join("a").build();
        var key = keyOf(ALGO.digest("a"));
        var secret = ByteString.copyFrom(key.secretKey().getScalar());
        assertArrayEquals(key.sign(new byte[] { 1 }).toBytes(),
                          ValueKeys.restore(join, secret).sign(new byte[] { 1 }).toBytes());
        assertThrows(IllegalStateException.class, () -> ValueKeys.restore(join, ByteString.EMPTY));
        var other = ByteString.copyFrom(keyOf(ALGO.digest("b")).secretKey().getScalar());
        assertThrows(IllegalStateException.class, () -> ValueKeys.restore(join, other));
        assertThrows(IllegalStateException.class, () -> ValueKeys.restore(ViewMember.getDefaultInstance(), secret));
    }
}
