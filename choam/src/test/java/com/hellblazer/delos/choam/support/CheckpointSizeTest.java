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
import com.hellblazer.delos.bloomFilters.BloomFilter;
import org.h2.mvstore.MVStore;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What is sent of a checkpoint has to fit in a message of the transport, which takes 4 MB
 *
 * @author hal.hildebrand
 */
public class CheckpointSizeTest {
    private static final int MB = 1024 * 1024;

    @Test
    public void theSegmentsOfALargeStateAreLarger() {
        long most = 8192L * BlockBuilders.MAX_SEGMENTS;
        assertEquals(8192, BlockBuilders.segmentSize(0, 8192));
        assertEquals(8192, BlockBuilders.segmentSize(most, 8192));
        assertEquals(2 * 8192, BlockBuilders.segmentSize(most + 1, 8192));
        assertEquals(8 * 8192, BlockBuilders.segmentSize(5 * most, 8192));
    }

    @Test
    public void theCrownOfTheMostSegmentsFits() {
        var algorithm = DigestAlgorithm.DEFAULT;
        var accumulator = new HexBloom.HexAccumulator(BlockBuilders.MAX_SEGMENTS, 2, algorithm.getOrigin());
        for (int i = 0; i < BlockBuilders.MAX_SEGMENTS; i++) {
            accumulator.add(CheckpointState.hashOf(algorithm, i, ByteString.EMPTY));
        }
        var size = accumulator.build().toHexBloome().getSerializedSize();
        assertTrue(size < 3 * MB, "size: " + size);
    }

    @Test
    public void aReplyHasNoMoreSegmentsThanFit() {
        try (var store = new MVStore.Builder().open()) {
            var segments = store.<Integer, byte[]>openMap("segments");
            for (int i = 0; i < 10; i++) {
                segments.put(i, new byte[MB]);
            }
            var state = new CheckpointState(Checkpoint.newBuilder().setCount(10).build(), segments);
            var have = new BloomFilter.IntBloomFilter(0x1638, 100, 0.0001);

            var reply = state.fetchSegments(have, 200);
            assertEquals(List.of(0, 1), reply.stream().map(Slice::getIndex).toList());
            assertTrue(CheckpointSegments.newBuilder().addAllSegments(reply).build().getSerializedSize() < 4 * MB);

            segments.put(0, new byte[5 * MB]);
            assertEquals(1, state.fetchSegments(have, 200).size(), "one is always given");
        }
    }
}
