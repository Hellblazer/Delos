/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Genesis;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.membership.Member;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Who forms the genesis of a group, and from what. The members named here form it, and no others, whatever the views of
 * the group are meanwhile. The id of the genesis view is the digest of this, so a member that is configured with that id
 * can tell the genesis of its group from any other.
 *
 * @param founders the ids of the founders, sorted. There are 3f + 1 or 3f + 2 of them, with f of at least 1
 * @param settings the digest of what the block is made from, see {@link #settings(DigestAlgorithm, int, List)}
 * @param nonce    tells this from another founding by the same members
 * @author hal.hildebrand
 */
public record Founding(List<Digest> founders, Digest settings, Digest nonce) {
    /**
     * Of the transactions of a genesis block that do not depend on the joins. The block has the joins and their events
     * too, which can take 3 MB, and has to fit in one message of the transport, which takes 4
     */
    static final int MAX_GENESIS_DATA = 768 * 1024;

    public Founding {
        founders = founders.stream().sorted().distinct().toList();
        if (!Dag.validate(founders.size())) {
            throw new IllegalArgumentException(
            "There must be 3f + 1 or 3f + 2 founders, with f of at least 1, not: " + founders.size());
        }
        Objects.requireNonNull(settings);
        Objects.requireNonNull(nonce);
    }

    public static Founding of(Collection<? extends Member> founders, Digest settings, Digest nonce) {
        return new Founding(founders.stream().map(Member::getId).toList(), settings, nonce);
    }

    public static Founding from(com.hellblazer.delos.choam.proto.Founding founding) {
        return new Founding(founding.getFoundersList().stream().map(Digest::from).toList(),
                            Digest.from(founding.getSettings()), Digest.from(founding.getNonce()));
    }

    /**
     * The digest of what the genesis block is made from, other than the joins of the founders. It is the same on every
     * founder, or they would make different blocks.
     *
     * @param checkpointBlockDelta see {@link Parameters#checkpointBlockDelta()}
     * @param genesisData          the transactions of the genesis block, but for those that depend on the joins
     * @throws IllegalArgumentException if the transactions are too large for a genesis block. What is left can be
     *                                  submitted once the group is founded
     */
    public static Digest settings(DigestAlgorithm algorithm, int checkpointBlockDelta, List<Transaction> genesisData) {
        var size = genesisData.stream().mapToLong(Transaction::getSerializedSize).sum();
        if (size > MAX_GENESIS_DATA) {
            throw new IllegalArgumentException(
            "The genesis data has: %s bytes, and a genesis block takes no more than: %s".formatted(size, MAX_GENESIS_DATA));
        }
        return algorithm.digest(Genesis.newBuilder()
                                       .setInitialView(Reconfigure.newBuilder().setCheckpointTarget(checkpointBlockDelta))
                                       .addAllInitialize(genesisData)
                                       .build()
                                       .toByteString());
    }

    /**
     * Whether the block is a genesis of the founding that has this digest: it holds that founding, its view and the view
     * of each join are named by the digest, and the joins are those of the founders. That says nothing of whether the
     * founders made it.
     */
    public static boolean isGenesisOf(Digest founding, Block block, DigestAlgorithm algorithm) {
        if (founding == null || !block.hasGenesis() || block.getHeader().getHeight() != 0) {
            return false;
        }
        var genesis = block.getGenesis();
        var view = genesis.getInitialView();
        try {
            var named = from(genesis.getFounding());
            return named.digest(algorithm).equals(founding) && named.toProto().equals(genesis.getFounding())
            && Digest.from(view.getId()).equals(founding) && view.getJoinsList()
                                                                 .stream()
                                                                 .map(j -> Digest.from(j.getMember().getVm().getId()))
                                                                 .toList()
                                                                 .equals(named.founders) && view.getJoinsList()
                                                                                                .stream()
                                                                                                .map(j -> Digest.from(
                                                                                                j.getMember()
                                                                                                 .getVm()
                                                                                                 .getView()))
                                                                                                .allMatch(
                                                                                                founding::equals)
            && HashedBlock.hasOwnBody(block, algorithm);
        } catch (RuntimeException | AssertionError e) { // a digest of the wrong size is an assertion
            return false;
        }
    }

    public Digest digest(DigestAlgorithm algorithm) {
        return algorithm.digest(toProto().toByteString());
    }

    /** How many of the founders certify a genesis, or countersign a join */
    public int quorum() {
        return Committee.quorumOf(founders.size());
    }

    public com.hellblazer.delos.choam.proto.Founding toProto() {
        return com.hellblazer.delos.choam.proto.Founding.newBuilder()
                                                        .addAllFounders(
                                                        founders.stream().map(Digest::toDigeste).toList())
                                                        .setSettings(settings.toDigeste())
                                                        .setNonce(nonce.toDigeste())
                                                        .build();
    }
}
