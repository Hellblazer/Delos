/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.CheckpointSegments;
import com.hellblazer.delos.choam.proto.Slice;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A reply which arrives after an assembly is over writes nothing.
 *
 * @author hal.hildebrand
 */
public class CheckpointAssemblerTest {

    @Test
    public void writesNothingAfterItIsCancelled() {
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var block = ByteString.copyFromUtf8("a segment of state");
        var crown = HexBloom.construct(1, Stream.of(DigestAlgorithm.DEFAULT.digest(block)),
                                       DigestAlgorithm.DEFAULT.getOrigin(), 2);
        var checkpoint = Checkpoint.newBuilder().setCount(1).setCrown(crown.toHexBloome()).build();
        var height = ULong.valueOf(3);
        var assembler = new CheckpointAssembler(List.of(), Duration.ofMillis(5), height, checkpoint, null, store, null,
                                                null, 0.125, DigestAlgorithm.DEFAULT);
        var reply = CheckpointSegments.newBuilder()
                                      .addSegments(Slice.newBuilder().setIndex(0).setBlock(block))
                                      .build();

        assembler.assembled.cancel(false);
        assembler.process(reply);

        assertEquals(0, store.createCheckpoint(height).size());
    }
}
