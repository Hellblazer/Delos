/*
 * Copyright (c) 2020, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.Slice;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStoreException;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.zip.GZIPInputStream;

/**
 * @author hal.hildebrand
 */
public class CheckpointState {
    public final Checkpoint             checkpoint;
    public final MVMap<Integer, byte[]> state;

    public CheckpointState(Checkpoint checkpoint, MVMap<Integer, byte[]> stored) {
        this.checkpoint = checkpoint;
        this.state = stored;
    }

    /**
     * The hash of a segment in the crown of its checkpoint. It covers the index: the crown does not depend on the order in
     * which hashes are added, and so would not tell segments that were put in the place of one another.
     */
    public static Digest hashOf(DigestAlgorithm algorithm, int index, ByteString segment) {
        return algorithm.digest(ByteString.copyFrom(ByteBuffer.allocate(Integer.BYTES).putInt(index).flip()), segment);
    }

    public void assemble(File file) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file);
             GZIPInputStream gis = new GZIPInputStream(assembled())) {
            Utils.copy(gis, fos);
        }
    }

    public InputStream assembled() {
        return new SequenceInputStream(new Enumeration<InputStream>() {
            int current = 0;

            @Override
            public boolean hasMoreElements() {
                return current < state.size();
            }

            @Override
            public InputStream nextElement() {
                if (current >= state.size()) {
                    throw new NoSuchElementException();
                }
                int c = current;
                current++;
                byte[] buf = state.get(c);
                return new ByteArrayInputStream(buf);
            }
        });
    }

    public void close() {
        state.clear();
    }

    /**
     * No more than fit in one reply, and at least one if any is asked for. The checkpoint can be removed meanwhile, as there
     * is a later one: then it is those read so far
     */
    public List<Slice> fetchSegments(BloomFilter<Integer> bff, int maxSegments) {
        List<Slice> slices = new ArrayList<>();
        int size = 0;
        for (int i = 0; i < checkpoint.getCount(); i++) {
            if (!bff.contains(i)) {
                var segment = segment(i);
                if (segment == null) {
                    break;
                }
                var slice = Slice.newBuilder().setIndex(i).setBlock(ByteString.copyFrom(segment)).build();
                size += slice.getSerializedSize();
                if (size > BlockStore.MAX_REPLY_BYTES && !slices.isEmpty()) {
                    break;
                }
                slices.add(slice);
                if (slices.size() >= maxSegments) {
                    break;
                }
            }
        }
        return slices;
    }

    private byte[] segment(int index) {
        try {
            return state.get(index);
        } catch (MVStoreException e) { // a page of a map that was removed, if the store is sound
            LoggerFactory.getLogger(CheckpointState.class)
                         .info("Cannot read segment: {} of: {}", index, checkpoint.getCount(), e);
            return null;
        }
    }

    public boolean validate(HexBloom diadem, Digest initial) {
        var crowns = diadem.crowns();
        var algorithm = crowns.get(0).getAlgorithm();
        var accumulator = new HexBloom.Accumulator(diadem.getCardinality(), crowns.size(), initial);
        state.keyIterator(0).forEachRemaining(i -> {
            accumulator.add(hashOf(algorithm, i, UnsafeByteOperations.unsafeWrap(state.get(i))));
        });
        var candidates = accumulator.wrappedCrowns();
        for (int i = 0; i < crowns.size(); i++) {
            if (!crowns.get(i).equals(candidates.get(i))) {
                LoggerFactory.getLogger(CheckpointState.class)
                             .warn("Crown[{}] expected: {} found: {}", i, crowns.get(i), candidates.get(i));
                return false;
            }
        }
        return true;
    }
}
