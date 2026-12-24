/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * @author hal.hildebrand
 */
public class SynchronizedBlockValidatorTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final Committee                  committee  = mock(Committee.class);
    private final BlockChainStateHolder      chainState = new BlockChainStateHolder(ALGO, 10);
    private       SynchronizedBlockValidator validator;
    private       HashedCertifiedBlock       head;

    @BeforeEach
    public void before() {
        SigningMember member = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        var params = RuntimeParameters.newBuilder()
                                      .setContext(new StaticContext<Member>(ALGO.getOrigin(), 0.2, List.of(member), 3))
                                      .setMember(member)
                                      .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                      .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                      .build();
        var control = new ControlStateHolder();
        control.start();
        var committeeState = new CommitteeStateHolder();
        committeeState.setCommittee(committee);
        when(committee.validate(any())).thenReturn(true);
        head = block(5, ALGO.digest("previous"));
        chainState.setHead(head);
        validator = new SynchronizedBlockValidator(control, chainState, committeeState, params,
                                                   mock(Combine.Transitions.class),
                                                   LoggerFactory.getLogger(SynchronizedBlockValidatorTest.class),
                                                   ALGO);
    }

    @Test
    public void defersLinkedBlock() {
        var next = block(6, head.hash);
        validator.processSynchronizedBlock(next.certifiedBlock);
        assertEquals(next.hash, chainState.pollPending().hash);
    }

    /** Certified by the committee, but the block below it is not the head */
    @Test
    public void refusesFirstBlockThatIsNotLinkedToTheHead() {
        var next = block(6, ALGO.digest("another chain"));
        assertThrows(IllegalStateException.class, () -> validator.processSynchronizedBlock(next.certifiedBlock));
        assertEquals(0, chainState.getPendingSize());
    }

    @Test
    public void refusesFirstBlockThatIsNotCertified() {
        when(committee.validate(any())).thenReturn(false);
        var next = block(6, head.hash);
        assertThrows(IllegalStateException.class, () -> validator.processSynchronizedBlock(next.certifiedBlock));
        assertEquals(0, chainState.getPendingSize());
    }

    /** The block processor checks it once the head has reached the block below it */
    @Test
    public void defersLaterBlockUnchecked() {
        var later = block(7, ALGO.digest("another chain"));
        validator.processSynchronizedBlock(later.certifiedBlock);
        assertEquals(later.hash, chainState.pollPending().hash);
        verify(committee, never()).validate(any());
    }

    private static HashedCertifiedBlock block(long height, Digest previous) {
        var body = Executions.getDefaultInstance();
        var header = HashedBlock.buildHeader(ALGO, body, previous, ULong.valueOf(height), ULong.valueOf(0),
                                             ALGO.getOrigin(), ULong.valueOf(0), ALGO.getOrigin());
        return new HashedCertifiedBlock(ALGO, CertifiedBlock.newBuilder()
                                                            .setBlock(Block.newBuilder()
                                                                           .setHeader(header)
                                                                           .setExecutions(body))
                                                            .build());
    }
}
