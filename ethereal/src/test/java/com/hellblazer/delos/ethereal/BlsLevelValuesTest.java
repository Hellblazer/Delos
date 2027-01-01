/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.bls.BLSKeyPair;
import com.hellblazer.delos.cryptography.bls.BLSPublicKey;
import com.hellblazer.delos.cryptography.bls.impl.TekuBLSProvider;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class BlsLevelValuesTest {
    private static final DigestAlgorithm ALGO    = DigestAlgorithm.DEFAULT;
    private static final int             MEMBERS = 4;
    private static final Digest          SEED    = ALGO.digest("the joins of the view");

    private BLSKeyPair[]   keys;
    private BLSPublicKey[] known;
    private LevelValues[]  values;

    @BeforeEach
    public void setup() {
        var random = new Random(0x1638);
        keys = Stream.generate(() -> BLSKeyPair.generate(random, TekuBLSProvider.getInstance()))
                     .limit(MEMBERS)
                     .toArray(BLSKeyPair[]::new);
        known = Stream.of(keys).map(BLSKeyPair::publicKey).toArray(BLSPublicKey[]::new);
        values = IntStream.range(0, MEMBERS).mapToObj(pid -> values(pid, SEED)).toArray(LevelValues[]::new);
    }

    private LevelValues values(int pid, Digest seed) {
        return new BlsLevelValues((short) pid, keys[pid].secretKey(), known, seed, ALGO, TekuBLSProvider.getInstance());
    }

    private static Unit unit(int creator, int epoch, int level, byte[] proof) {
        return PreUnit.newFreeUnit((short) creator, epoch, new Unit[MEMBERS], level, ByteString.EMPTY, ALGO,
                                   new Signer.MockSigner(SignatureAlgorithm.DEFAULT, ULong.MIN), proof);
    }

    private List<Unit> dealt(int epoch, int... creators) {
        return IntStream.of(creators).mapToObj(c -> unit(c, epoch, 0, values[c].prove(epoch, 0))).toList();
    }

    /** One value for each member that shows one, whatever the order, and all of them count */
    @Test
    public void everyValueCountsForTheDraw() {
        var all = Ethereal.drawOf(dealt(1, 0, 1, 2, 3), values[0], 1, ALGO);
        assertNotNull(all);
        assertEquals(all, Ethereal.drawOf(dealt(1, 3, 1, 0, 2), values[2], 1, ALGO));
        assertNotEquals(all, Ethereal.drawOf(dealt(2, 0, 1, 2, 3), values[0], 1, ALGO));
        var without = new HashSet<Digest>();
        without.add(all);
        for (var three : new int[][] { { 1, 2, 3 }, { 0, 2, 3 }, { 0, 1, 3 }, { 0, 1, 2 } }) {
            assertTrue(without.add(Ethereal.drawOf(dealt(1, three), values[0], 1, ALGO)));
        }
    }

    /** With a false proof a member gets nothing but to be left out */
    @Test
    public void aFalseProofIsLeftOutOfTheDraw() {
        var units = new ArrayList<>(dealt(1, 0, 1, 2));
        var expected = Ethereal.drawOf(units, values[0], 1, ALGO);
        units.add(unit(3, 1, 0, values[2].prove(1, 0)));
        assertEquals(expected, Ethereal.drawOf(units, values[0], 1, ALGO));
    }

    /** As many members as may be faulty would know the draw before it is made */
    @Test
    public void thereIsNoDrawOfAsManyAsMayBeFaulty() {
        assertNull(Ethereal.drawOf(dealt(1, 2), values[0], 1, ALGO));
        assertNotNull(Ethereal.drawOf(dealt(1, 2, 3), values[0], 1, ALGO));
        assertNull(Ethereal.drawOf(List.of(), values[0], 0, ALGO));
    }

    @Test
    public void allMembersGetTheSameValue() {
        var all = new HashSet<Digest>();
        for (int epoch = 0; epoch < 2; epoch++) {
            for (int level = 0; level < 5; level++) {
                for (int creator = 0; creator < MEMBERS; creator++) {
                    var proof = values[creator].prove(epoch, level);
                    assertEquals(values[creator].proofLength(), proof.length);
                    assertArrayEquals(proof, values[creator].prove(epoch, level));
                    var value = values[0].value(unit(creator, epoch, level, proof));
                    assertNotNull(value);
                    for (var other : values) {
                        assertEquals(value, other.value(unit(creator, epoch, level, proof)));
                    }
                    assertTrue(all.add(value));
                }
            }
        }
    }

    @Test
    public void whatProvesNothingHasNoValue() {
        var proof = values[1].prove(2, 3);
        assertNotNull(values(0, SEED).value(unit(1, 2, 3, proof)));

        assertNull(values(0, SEED).value(unit(2, 2, 3, proof)), "of another member");
        assertNull(values(0, SEED).value(unit(1, 1, 3, proof)), "of another epoch");
        assertNull(values(0, SEED).value(unit(1, 2, 4, proof)), "of another level");
        assertNull(values(0, SEED).value(unit(1, 2, 3, values(1, ALGO.digest("other")).prove(2, 3))), "of another view");
        assertNull(values(0, SEED).value(unit(1, 2, 3, new byte[proof.length])), "not a signature");
        assertNull(values(0, SEED).value(unit(1, 2, 3, new byte[7])), "too short");
        for (int bit = 0; bit < 8; bit++) {
            var changed = proof.clone();
            changed[0] ^= (byte) (1 << bit);
            assertNull(values(0, SEED).value(unit(1, 2, 3, changed)), "changed bit: " + bit);
        }
    }

    @Test
    public void aMemberWithoutAKeyHasNoValue() {
        var proof = values[1].prove(0, 0);
        known[1] = null;
        assertNull(values(0, SEED).value(unit(1, 0, 0, proof)));
    }

    /** A proof of possession can be copied with the key */
    @Test
    public void aMemberWithTheKeyOfAnotherCannotUseItsProofs() {
        known[2] = known[1];
        var all = values(0, SEED);
        var proof = values[1].prove(0, 4);
        assertNotNull(all.value(unit(1, 0, 4, proof)));
        assertNull(all.value(unit(2, 0, 4, proof)));
    }
}
