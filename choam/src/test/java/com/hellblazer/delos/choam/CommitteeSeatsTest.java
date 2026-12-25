/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Certification;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.choam.proto.Genesis;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Join;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.choam.support.CommitteeSynchronizer;
import com.hellblazer.delos.choam.support.GenesisFormation;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * How many must have signed a block depends on the committee that made it, and not on the size the group has now.
 *
 * @author hal.hildebrand
 */
public class CommitteeSeatsTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private List<SigningMember> members;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGO), entropy);
        members = IntStream.range(0, 13)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
    }

    @Test
    public void aBlockOfASmallCommitteeIsStillValidWhenTheGroupHasGrown() {
        var committee = committee(4, 4, 13);

        assertTrue(committee.validate(signedBy(4)));
        assertTrue(committee.validate(signedBy(2)));
        assertFalse(committee.validate(signedBy(1)));
    }

    @Test
    public void theFaultyOfALargeCommitteeCannotSignForItWhenTheGroupHasShrunk() {
        var committee = committee(7, 7, 4);

        assertFalse(committee.validate(signedBy(2)));
        assertTrue(committee.validate(signedBy(3)));
    }

    @Test
    public void aSeatWithoutAKeyCounts() {
        assertFalse(committee(7, 5, 7).validate(signedBy(2)));
    }

    @Test
    public void theToleranceOfACommittee() {
        assertEquals(List.of(0, 1, 1, 2, 2, 3, 4),
                     IntStream.of(1, 4, 6, 7, 9, 10, 13).mapToObj(Committee::toleranceOf).toList());
    }

    /** A member that joins has checked the chain down to its genesis. That was made when the group was small */
    @Test
    public void genesisOfASmallerGroup() {
        var joins = Reconfigure.newBuilder();
        members.subList(0, 4)
               .forEach(m -> joins.addJoins(Join.newBuilder()
                                                .setMember(SignedViewMember.newBuilder()
                                                                           .setVm(ViewMember.newBuilder()
                                                                                            .setId(
                                                                                            m.getId().toDigeste())))));
        var genesis = Block.newBuilder().setGenesis(Genesis.newBuilder().setInitialView(joins));
        var choam = choam(13);
        var formation = new GenesisFormation(choam, LoggerFactory.getLogger(CommitteeSeatsTest.class));

        assertTrue(formation.validateRegeneration(signedBy(2, genesis)));
        assertFalse(formation.validateRegeneration(signedBy(1, genesis)));
        assertFalse(formation.validate(signedBy(4, genesis)), "nothing vouches for this one");
    }

    /** With fewer, the others can have certified another genesis with other founders */
    @Test
    public void allFoundersCertifyAGenesis() {
        var joins = Reconfigure.newBuilder();
        members.subList(0, 4)
               .forEach(m -> joins.addJoins(Join.newBuilder()
                                                .setMember(SignedViewMember.newBuilder()
                                                                           .setVm(ViewMember.newBuilder()
                                                                                            .setId(
                                                                                            m.getId().toDigeste())))));
        var genesis = Block.newBuilder().setGenesis(Genesis.newBuilder().setInitialView(joins));
        var formation = new GenesisFormation(choam(4), LoggerFactory.getLogger(CommitteeSeatsTest.class));

        assertTrue(formation.validate(signedBy(4, genesis)));
        assertFalse(formation.validate(signedBy(3, genesis)));
    }

    private Committee committee(int seats, int keyed, int group) {
        var choam = choam(group);
        Map<Member, Verifier> validators = new HashMap<>();
        members.subList(0, keyed).forEach(m -> validators.put(m, m));
        return new CommitteeSynchronizer(choam, validators, seats, LoggerFactory.getLogger(CommitteeSeatsTest.class));
    }

    private CHOAM choam(int group) {
        var context = new StaticContext<>(ALGO.getOrigin(), List.<Member>copyOf(members.subList(0, group)),
                                                  (short) group, 3, 0.99999, 0.2, group);
        var params = Parameters.newBuilder()
                               .setGenesisViewId(ALGO.getLast())
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(members.getFirst())
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        var choam = mock(CHOAM.class);
        when(choam.params()).thenReturn(params);
        return choam;
    }

    private HashedCertifiedBlock signedBy(int count) {
        return signedBy(count, Block.newBuilder().setExecutions(Executions.getDefaultInstance()));
    }

    private HashedCertifiedBlock signedBy(int count, Block.Builder body) {
        var header = Header.newBuilder().setHeight(1).setBodyHash(HashedBlock.hashBody(body.build(), ALGO).toDigeste());
        var block = body.setHeader(header).build();
        var certified = CertifiedBlock.newBuilder().setBlock(block);
        members.subList(0, count)
               .forEach(m -> certified.addCertifications(Certification.newBuilder()
                                                                      .setId(m.getId().toDigeste())
                                                                      .setSignature(
                                                                      m.sign(block.getHeader().toByteString())
                                                                       .toSig())));
        return new HashedCertifiedBlock(ALGO, certified.build());
    }
}
