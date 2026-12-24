/*
 * Copyright (c) 2020, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.Message;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Genesis;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Digeste;
import org.joou.ULong;
import org.joou.Unsigned;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public class HashedBlock implements Comparable<HashedBlock> {
    public final Block  block;
    public final Digest hash;

    public HashedBlock(DigestAlgorithm digestAlgorithm, Block block) {
        this(digestAlgorithm.digest(block.toByteString()), block);
    }

    HashedBlock(Digest hash) {
        this.hash = hash;
        block = null;
    }

    HashedBlock(Digest hash, Block block) {
        this.hash = hash;
        this.block = block;
    }

    public static Header buildHeader(DigestAlgorithm digestAlgorithm, Message body, Digest previous, ULong height,
                                     ULong lastCheckpoint, Digest lastCheckpointHash, ULong lastReconfig,
                                     Digest lastReconfigHash) {
        return Header.newBuilder()
                     .setLastCheckpoint(lastCheckpoint == null ? 0 : lastCheckpoint.longValue())
                     .setLastCheckpointHash(lastCheckpointHash.toDigeste())
                     .setLastReconfig(lastReconfig == null ? 0 : lastReconfig.longValue())
                     .setLastReconfigHash(lastReconfigHash.toDigeste())
                     .setHeight(height.longValue())
                     .setPrevious(previous.toDigeste())
                     .setBodyHash(digestAlgorithm.digest(body.toByteString().asReadOnlyByteBufferList()).toDigeste())
                     .build();
    }

    /** Canonical hash of block */
    public static Digest hash(Block block, DigestAlgorithm algo) {
        return algo.digest(block.toByteString().asReadOnlyByteBufferList());
    }

    public static Digest hash(Header header, DigestAlgorithm algo) {
        return algo.digest(header.toByteString());
    }

    /**
     * Whether the body of the block is the one that its header names.
     * <p>
     * The header of a genesis block made by an earlier build names the hash of the initial view only. It says nothing of
     * the initialization transactions, and the chains that have such a block keep it, so this accepts either. Which of
     * the two a header names is for its founders to say, since they sign it.
     */
    public static boolean hasOwnBody(Block block, DigestAlgorithm algo) {
        // The name is not parsed: it need not be a digest
        var named = block.getHeader().getBodyHash();
        if (block.hasGenesis()) {
            var genesis = block.getGenesis();
            // The bytes of a view can parse as a genesis body, with the hash that an earlier build names for the view.
            // Such a body has no initial view.
            return genesis.hasInitialView() && (hashBody(block, algo).toDigeste().equals(named) || hasInitialView(
            genesis, named, algo));
        }
        return hashBody(block, algo).toDigeste().equals(named);
    }

    private static boolean hasInitialView(Genesis genesis, Digeste named, DigestAlgorithm algo) {
        var view = genesis.getInitialView();
        // The bytes of a genesis body can parse as a view, with the hash that a header names for the body. They leave
        // unknown fields, and the view of an earlier build has none.
        return view.getUnknownFields().asMap().isEmpty() && algo.digest(view.toByteString()).toDigeste().equals(named);
    }

    /** The hash that the header of the block names as that of its body. See {@link #hasOwnBody} for genesis blocks */
    public static Digest hashBody(Block block, DigestAlgorithm algo) {
        List<ByteBuffer> buffers = new ArrayList<>();
        switch (block.getBodyCase()) {
        case BODY_NOT_SET:
            break;
        case ASSEMBLE:
            buffers.addAll(block.getAssemble().toByteString().asReadOnlyByteBufferList());
            break;
        case CHECKPOINT:
            buffers.addAll(block.getCheckpoint().toByteString().asReadOnlyByteBufferList());
            break;
        case EXECUTIONS:
            buffers.addAll(block.getExecutions().toByteString().asReadOnlyByteBufferList());
            break;
        case GENESIS:
            buffers.addAll(block.getGenesis().toByteString().asReadOnlyByteBufferList());
            break;
        case RECONFIGURE:
            buffers.addAll(block.getReconfigure().toByteString().asReadOnlyByteBufferList());
            break;
        default:
            break;

        }
        return algo.digest(buffers);
    }

    public static ULong height(Block block) {
        return Unsigned.ulong(block.getHeader().getHeight());
    }

    public static ULong height(CertifiedBlock cb) {
        return height(cb.getBlock());
    }

    @Override
    public int compareTo(HashedBlock o) {
        return hash.equals(o.hash) ? 0 : height().compareTo(o.height());
    }

    public Digest getPrevious() {
        return new Digest(block.getHeader().getPrevious());
    }

    public ULong height() {
        return height(block);
    }

    @Override
    public String toString() {
        return "hb" + hash.toString() + " height: " + height();
    }

    public static class NullBlock extends HashedBlock {

        public NullBlock(DigestAlgorithm algo) {
            super(algo.getOrigin(), null);
        }

        @Override
        public int compareTo(HashedBlock o) {
            if (this == o) {
                return 0;
            }
            return -1;
        }

        @Override
        public ULong height() {
            return null;
        }
    }
}
