/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Digeste;
import org.junit.jupiter.api.Test;

import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Which members are left out when a new block is passed on */
public class BlockMakersTest {
    private static final Digest[] MEMBERS = IntStream.range(0, 4)
                                                     .mapToObj(i -> DigestAlgorithm.DEFAULT.digest("member " + i))
                                                     .toArray(Digest[]::new);

    private       boolean     lastHasSeat = true;
    private final BlockMakers makers      = new BlockMakers(id -> !MEMBERS[3].equals(id) || lastHasSeat);

    @Test
    void thoseThatCertifiedABlockHaveIt() {
        assertThat(having(block(5, 3, 0, 1, 2))).containsExactly(0, 1, 2);
    }

    @Test
    void oneThatKeepsUpCanBeMissingFromABlock() {
        having(block(5, 3, 0, 1, 3));
        assertThat(having(block(6, 3, 0, 1, 2))).containsExactly(0, 1, 2, 3);
        assertThat(having(block(5 + BlockMakers.RECENT, 3, 0, 1, 2))).containsExactly(0, 1, 2, 3);
        assertThat(having(block(6 + BlockMakers.RECENT, 3, 0, 1, 2))).containsExactly(0, 1, 2);
    }

    /** It has not begun the view yet, and would come late to each view after it */
    @Test
    void oneThatHasNotCertifiedInThisViewGetsTheBlocks() {
        having(block(5, 3, 0, 1, 2, 3));
        assertThat(having(block(7, 6, 0, 1, 2))).containsExactly(0, 1, 2);
        having(block(5, 3, 0, 1, 2, 3)); // comes late, and tells nothing of the present view
        assertThat(having(block(8, 6, 0, 1, 2))).containsExactly(0, 1, 2);
    }

    @Test
    void allGetTheGenesis() {
        assertThat(having(block(0, 0, 0, 1, 2, 3).setBlock(
        Block.newBuilder().setHeader(header(0, 0)).setGenesis(Genesis.getDefaultInstance())))).isEmpty();
    }

    @Test
    void allGetTheBlockThatEndsAView() {
        having(block(5, 3, 0, 1, 2, 3));
        assertThat(having(block(6, 3, 0, 1, 2, 3).setBlock(
        Block.newBuilder().setHeader(header(6, 3)).setReconfigure(Reconfigure.getDefaultInstance())))).isEmpty();
    }

    /** Certifications beyond those that make a block genuine can be made up */
    @Test
    void whatIsNoCertificationOfASeatIsPassedOver() {
        lastHasSeat = false;
        var block = block(5, 3, 0, 3, 1);
        block.addCertifications(Certification.newBuilder().setId(Digeste.newBuilder().setType(1).addHash(1)));
        block.addCertifications(Certification.getDefaultInstance());
        assertThat(having(block)).containsExactly(0, 1);
        lastHasSeat = true;
        assertThat(having(block(6, 3, 0, 1))).containsExactly(0, 1);
    }

    @Test
    void noneHasWhatIsNoBlock() {
        assertThat(makers.apply(ByteString.copyFromUtf8("no block")).test(MEMBERS[0])).isFalse();
    }

    private int[] having(CertifiedBlock.Builder block) {
        var has = makers.apply(block.build().toByteString());
        return IntStream.range(0, MEMBERS.length).filter(i -> has.test(MEMBERS[i])).toArray();
    }

    private static CertifiedBlock.Builder block(long height, long view, int... certifiedBy) {
        var block = CertifiedBlock.newBuilder()
                                  .setBlock(Block.newBuilder()
                                                 .setHeader(header(height, view))
                                                 .setExecutions(Executions.getDefaultInstance()));
        for (var i : certifiedBy) {
            block.addCertifications(Certification.newBuilder().setId(MEMBERS[i].toDigeste()));
        }
        return block;
    }

    private static Header header(long height, long view) {
        return Header.newBuilder().setHeight(height).setLastReconfig(view).build();
    }
}
