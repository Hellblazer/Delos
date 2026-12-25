/*
 * Copyright (c) 2020, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.Message;
import com.hellblazer.delos.choam.proto.Assemble;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.choam.proto.Genesis;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.joou.ULong;
import org.joou.Unsigned;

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
                     .setBodyHash(hashBody(withBody(body), digestAlgorithm).toDigeste())
                     .build();
    }

    /** Canonical hash of block */
    public static Digest hash(Block block, DigestAlgorithm algo) {
        return algo.digest(block.toByteString().asReadOnlyByteBufferList());
    }

    public static Digest hash(Header header, DigestAlgorithm algo) {
        return algo.digest(header.toByteString());
    }

    /** Whether the block has a body, and it is the one that its header names */
    public static boolean hasOwnBody(Block block, DigestAlgorithm algo) {
        // The name is not parsed: it need not be a digest
        return block.getBodyCase() != Block.BodyCase.BODY_NOT_SET && hashBody(block, algo).toDigeste()
                                                                                          .equals(block.getHeader()
                                                                                                       .getBodyHash());
    }

    /**
     * The hash that the header of the block names as that of its body: of all of the block but the header. That includes
     * which kind of body it is. The bytes of one kind can parse as another, and the certifications cover the header only.
     */
    public static Digest hashBody(Block block, DigestAlgorithm algo) {
        return algo.digest(block.toBuilder().clearHeader().build().toByteString().asReadOnlyByteBufferList());
    }

    private static Block withBody(Message body) {
        var block = Block.newBuilder();
        return (switch (body) {
            case Genesis genesis -> block.setGenesis(genesis);
            case Reconfigure reconfigure -> block.setReconfigure(reconfigure);
            case Checkpoint checkpoint -> block.setCheckpoint(checkpoint);
            case Executions executions -> block.setExecutions(executions);
            case Assemble assemble -> block.setAssemble(assemble);
            default -> throw new IllegalArgumentException("Not the body of a block: " + body.getClass());
        }).build();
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
