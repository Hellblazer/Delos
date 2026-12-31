/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * When a committee draws for the next view, and what depends on the draw
 *
 * @author hal.hildebrand
 */
public class NextDrawTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private static Digest draw(int epoch) {
        return ALGO.digest("draw of " + epoch);
    }

    /** @return the last epoch, if the keys are settled by what is ordered in the epoch given */
    private static int last(NextDraw next, int settledIn) {
        for (int e = 0; e < 100; e++) {
            if (next.begins(e, e > settledIn)) {
                return e;
            }
            var epoch = e;
            next.drawn(() -> draw(epoch));
        }
        return fail("no last epoch");
    }

    @Test
    public void theDrawIsOfTheEpochBeforeTheLast() {
        var next = new NextDraw(6);
        assertEquals(6, last(next, 1));
        assertEquals(draw(5), next.get());
    }

    /** What is drawn in the epoch in which the keys are settled may be known to the last who sends one */
    @Test
    public void keysThatAreLateMakeTheViewLonger() {
        for (int settledIn = 4; settledIn < 9; settledIn++) {
            var next = new NextDraw(6);
            assertEquals(Math.max(6, settledIn + 2), last(next, settledIn));
            assertEquals(draw(Math.max(5, settledIn + 1)), next.get(), "settled in: " + settledIn);
        }
    }

    @Test
    public void theViewGoesOnUntilSomethingIsDrawn() {
        var next = new NextDraw(1);
        assertFalse(next.begins(0, true));
        next.drawn(() -> null);
        assertTrue(next.isNow());
        assertFalse(next.begins(1, true));
        next.drawn(() -> draw(1));
        assertFalse(next.isNow());
        assertTrue(next.begins(2, true));
        assertEquals(draw(1), next.get());
    }

    /** No draw is asked for that is not needed, as its proofs would be checked for nothing */
    @Test
    public void asksOnlyForTheDrawThatCounts() {
        var next = new NextDraw(3);
        next.begins(0, true);
        next.drawn(() -> fail("too early"));
        next.begins(1, false);
        next.drawn(() -> fail("too early"));
        next.begins(2, false);
        next.drawn(() -> fail("the keys are not settled"));
    }

    @Test
    public void onlyTheDrawPicksTheCommitteeAndTheValues() {
        var one = view(Reconfigure.newBuilder().setCheckpointTarget(1).setDraw(draw(1).toDigeste()));
        var other = view(Reconfigure.newBuilder().setCheckpointTarget(2).setDraw(draw(1).toDigeste()));
        assertNotEquals(one.hash, other.hash);
        assertEquals(draw(1), CommitteeDraw.of(one));
        assertEquals(CommitteeDraw.of(one), CommitteeDraw.of(other));
        assertNotEquals(CommitteeDraw.cut(draw(1), ALGO), CommitteeDraw.seed(draw(1), ALGO));
        assertNotEquals(CommitteeDraw.cut(draw(1), ALGO), CommitteeDraw.cut(draw(2), ALGO));

        var genesis = new HashedBlock(ALGO, Block.newBuilder()
                                                 .setGenesis(com.hellblazer.delos.choam.proto.Genesis.getDefaultInstance())
                                                 .build());
        assertEquals(genesis.hash, CommitteeDraw.of(genesis));
    }

    private static HashedBlock view(Reconfigure.Builder view) {
        var header = HashedBlock.buildHeader(ALGO, view.build(), ALGO.getOrigin(), org.joou.ULong.valueOf(1),
                                             org.joou.ULong.valueOf(0), ALGO.getOrigin(), org.joou.ULong.valueOf(0),
                                             ALGO.getOrigin());
        return new HashedBlock(ALGO, Block.newBuilder().setHeader(header).setReconfigure(view).build());
    }
}
