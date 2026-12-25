/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.BlockStore;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.membership.Member;
import org.joou.ULong;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Function;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;

/**
 * @author hal.hildebrand
 */
public class TestChain {

    private final BlockStore                            store;
    private       Reconfigure                           view;
    private final Function<Header, List<Certification>> certify;
    private       HashedCertifiedBlock anchor;
    private       HashedCertifiedBlock checkpoint;
    private       HashedCertifiedBlock genesis;
    private       HashedCertifiedBlock lastBlock;
    private       HashedCertifiedBlock lastView;
    private       HashedCertifiedBlock synchronizeCheckpoint;
    private       HashedCertifiedBlock synchronizeView;

    public TestChain(BlockStore store) {
        this(store, Reconfigure.getDefaultInstance(), _ -> List.of());
    }

    /**
     * A chain whose view blocks seat the supplied view and whose blocks carry the supplied certifications, so that a
     * node which synchronizes from it can validate and apply it
     */
    public TestChain(BlockStore store, Reconfigure view, Function<Header, List<Certification>> certify) {
        this.store = store;
        this.view = view;
        this.certify = certify;
    }

    /**
     * A chain a joiner can verify down to genesis: every view is the whole of the members, each with a consensus key,
     * and each block carries the certification of all of them
     */
    public static TestChain certifiedBy(BlockStore store, List<Member> members, SecureRandom entropy) {
        var keys = new LinkedHashMap<Member, KeyPair>();
        members.forEach(m -> keys.put(m, SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)));
        var view = Reconfigure.newBuilder()
                              .addAllJoins(keys.entrySet().stream().map(e -> join(e.getKey(), e.getValue())).toList())
                              .build();
        return new TestChain(store, view, header -> keys.entrySet()
                                                        .stream()
                                                        .map(e -> certification(header, e.getKey(), e.getValue()))
                                                        .toList());
    }

    private static Join join(Member member, KeyPair consensusKey) {
        return Join.newBuilder()
                   .setMember(SignedViewMember.newBuilder()
                                              .setVm(ViewMember.newBuilder()
                                                               .setId(member.getId().toDigeste())
                                                               .setConsensusKey(bs(consensusKey.getPublic()))))
                   .build();
    }

    private static Certification certification(Header header, Member member, KeyPair consensusKey) {
        return Certification.newBuilder()
                            .setId(member.getId().toDigeste())
                            .setSignature(
                            new SignerImpl(consensusKey.getPrivate(), ULong.MIN).sign(header.toByteString()).toSig())
                            .build();
    }

    /** A checkpoint of the supplied state, in segments of the supplied size */
    public TestChain checkpoint(File state, int segmentSize) {
        checkpoint = lastBlock = checkpointBlock(state, segmentSize);
        return this;
    }

    public TestChain anchor() {
        anchor = lastBlock;
        LoggerFactory.getLogger(TestChain.class).debug("Anchor: {}", lastBlock.hash);
        return this;
    }

    public TestChain checkpoint() {
        checkpoint = lastBlock = checkpointBlock();
        return this;
    }

    /** Of the members that the first view seats, as its genesis block has it */
    public Founding founding() {
        return new Founding(view.getJoinsList().stream().map(j -> Digest.from(j.getMember().getVm().getId())).toList(),
                            DigestAlgorithm.DEFAULT.getOrigin(), DigestAlgorithm.DEFAULT.getOrigin());
    }

    private Genesis genesisBody() {
        if (view.getJoinsCount() == 0) {
            return Genesis.newBuilder().setInitialView(view).build();
        }
        var founding = founding();
        var id = founding.digest(DigestAlgorithm.DEFAULT).toDigeste();
        var founders = view.toBuilder().setId(id).clearJoins();
        view.getJoinsList()
            .stream()
            .sorted(Comparator.comparing(j -> Digest.from(j.getMember().getVm().getId())))
            .forEach(j -> {
                var join = j.toBuilder();
                join.getMemberBuilder().getVmBuilder().setView(id);
                founders.addJoins(join);
            });
        return Genesis.newBuilder().setInitialView(founders).setFounding(founding.toProto()).build();
    }

    public TestChain genesis() {
        genesis = certified(Block.newBuilder()
                                 .setHeader(Header.newBuilder()
                                                  .setHeight(0)
                                                  .setPrevious(DigestAlgorithm.DEFAULT.getOrigin().toDigeste())
                                                  .setLastCheckpoint(-1)
                                                  .setLastReconfig(-1))
                                 .setGenesis(genesisBody())
                                 .build());
        store.put(genesis);
        lastBlock = lastView = checkpoint = genesis;
        return this;
    }

    public HashedCertifiedBlock getAnchor() {
        return anchor;
    }

    public HashedCertifiedBlock getGenesis() {
        return genesis;
    }

    public HashedCertifiedBlock getLastBlock() {
        return lastBlock;
    }

    public HashedCertifiedBlock getSynchronizeCheckpoint() {
        return synchronizeCheckpoint;
    }

    public HashedCertifiedBlock getSynchronizeView() {
        return synchronizeView;
    }

    public TestChain synchronizeCheckpoint() {
        synchronizeCheckpoint = checkpoint = lastBlock = checkpointBlock();
        return this;
    }

    public TestChain synchronizeView() {
        synchronizeView = lastView = lastBlock = reconfigureBlock();
        return this;
    }

    public TestChain userBlocks(int count) {
        for (int i = 0; i < count; i++) {
            lastBlock = userBlock();
        }
        return this;
    }

    /** The view blocks from here on seat this view */
    public TestChain viewChange(Reconfigure next) {
        view = next;
        return viewChange();
    }

    public TestChain viewChange() {
        lastView = lastBlock = reconfigureBlock();
        return this;
    }

    /** A block is taken only with the body that its header names, so each header here names it */
    private HashedCertifiedBlock certified(Block content) {
        var block = content.toBuilder()
                           .setHeader(content.getHeader()
                                             .toBuilder()
                                             .setBodyHash(
                                             HashedBlock.hashBody(content, DigestAlgorithm.DEFAULT).toDigeste()))
                           .build();
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                               .setBlock(block)
                                                                               .addAllCertifications(
                                                                               certify.apply(block.getHeader()))
                                                                               .build());
    }

    private Header.Builder header() {
        return Header.newBuilder()
                     .setLastCheckpoint(checkpoint.height().longValue())
                     .setLastCheckpointHash(checkpoint.hash.toDigeste())
                     .setLastReconfig(lastView.height().longValue())
                     .setLastReconfigHash(lastView.hash.toDigeste())
                     .setHeight(lastBlock.height().add(1).longValue())
                     .setPrevious(lastBlock.hash.toDigeste());
    }

    private HashedCertifiedBlock append(Block block) {
        lastBlock = certified(block);
        store.put(lastBlock);
        return lastBlock;
    }

    private HashedCertifiedBlock checkpointBlock() {
        return checkpointBlock(null, 1);
    }

    private HashedCertifiedBlock checkpointBlock(File state, int segmentSize) {
        append(Block.newBuilder()
                    .setHeader(header())
                    .setCheckpoint(CHOAM.checkpoint(DigestAlgorithm.DEFAULT, state, segmentSize, checkpoint.hash, 2,
                                                    DigestAlgorithm.DEFAULT.getOrigin()))
                    .build());
        LoggerFactory.getLogger(TestChain.class).debug("Checkpoint: {}", lastBlock.hash);
        return lastBlock;
    }

    private HashedCertifiedBlock reconfigureBlock() {
        append(Block.newBuilder().setHeader(header()).setReconfigure(view).build());
        LoggerFactory.getLogger(TestChain.class).debug("Reconfigure: {}", lastBlock.hash);
        return lastBlock;
    }

    private HashedCertifiedBlock userBlock() {
        append(Block.newBuilder().setHeader(header()).setExecutions(Executions.getDefaultInstance()).build());
        LoggerFactory.getLogger(TestChain.class).debug("Executions: {}", lastBlock.hash);
        return lastBlock;
    }
}
