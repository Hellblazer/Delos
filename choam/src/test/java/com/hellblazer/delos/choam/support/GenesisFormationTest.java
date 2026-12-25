/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.choam.proto.Genesis;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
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
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * A member that has no block yet takes the genesis of its group, and no other block
 *
 * @author hal.hildebrand
 */
public class GenesisFormationTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final CHOAM         choam = mock(CHOAM.class);
    private       List<Member>  members;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGO), entropy);
        members = IntStream.range(0, 5)
                           .mapToObj(_ -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
    }

    @Test
    public void onlyTheGenesisItHasFound() {
        var formation = formation(0, genesis(1));

        assertTrue(formation.validate(genesis(1)));
        assertFalse(formation.validate(genesis(2)));
        assertFalse(formation.validate(certified(Block.newBuilder().setExecutions(Executions.getDefaultInstance()))));
    }

    @Test
    public void noneUntilItHasFoundOne() {
        var formation = formation(4, null);
        assertNull(formation.genesis());
        assertFalse(formation.validate(genesis(1)));

        formation.elected(genesis(1));
        assertTrue(formation.validate(genesis(1)));
        assertFalse(formation.validate(genesis(2)));
    }

    @Test
    public void appliesTheGenesis() {
        var genesis = genesis(1);
        formation(0, genesis).accept(genesis);

        verify(choam).acceptGenesis(genesis);
    }

    @Test
    public void onlyFoundersAreMembers() {
        assertTrue(formation(0, null).isMember());
        assertFalse(formation(4, null).isMember());
    }

    @Test
    public void aNewViewDoesNotTouchTheGenesis() {
        var formation = formation(0, genesis(1));
        var view = new StaticContext<>(ALGO.getOrigin(), 0.2, members.subList(1, 5), 3);
        formation.nextView(ALGO.getLast(), view);

        verify(choam).addPendingView(ALGO.getLast(), view);
        assertEquals(genesis(1).hash, formation.genesis().hash);
        assertFalse(choam.params().context().isMember(members.getFirst()));
    }

    private GenesisFormation formation(int member, HashedCertifiedBlock genesis) {
        var params = Parameters.newBuilder()
                               .setFounding(
                               Founding.of(members.subList(0, 4), ALGO.getOrigin(), ALGO.getOrigin()))
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(new DelegatedContext<>(
                                                       new StaticContext<>(ALGO.getOrigin(), 0.2, members, 3)))
                                                       .setMember((SigningMember) members.get(member))
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        when(choam.params()).thenReturn(params);
        return new GenesisFormation(choam, genesis, LoggerFactory.getLogger(getClass()));
    }

    private HashedCertifiedBlock genesis(int target) {
        return certified(Block.newBuilder()
                              .setGenesis(Genesis.newBuilder()
                                                 .setInitialView(
                                                 Reconfigure.newBuilder().setCheckpointTarget(target))));
    }

    private HashedCertifiedBlock certified(Block.Builder body) {
        var hash = HashedBlock.hashBody(body.build(), ALGO).toDigeste();
        return new HashedCertifiedBlock(ALGO, CertifiedBlock.newBuilder()
                                                            .setBlock(
                                                            body.setHeader(Header.newBuilder().setBodyHash(hash)))
                                                            .build());
    }
}
