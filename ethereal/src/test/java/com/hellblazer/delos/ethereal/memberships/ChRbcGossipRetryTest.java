/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.memberships;

import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.Processor;
import com.hellblazer.delos.ethereal.memberships.comm.Gossiper;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import io.grpc.Status;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * The gossip loop talks to one partner at a time, so whatever a failing partner costs the gossip thread, every other
 * partner waits for.
 *
 * @author hal.hildebrand
 */
public class ChRbcGossipRetryTest {

    private final List<Long>    sleeps = new ArrayList<>();
    private final Digest        id     = DigestAlgorithm.DEFAULT.getOrigin();
    private final SigningMember self   = mock(SigningMember.class);
    private       ChRbcGossip   gossip;

    @AfterEach
    public void after() {
        if (gossip != null) {
            gossip.stop();
        }
    }

    @Test
    public void aFailedPeerCostsNoSleepByDefault() {
        gossip = new ChRbcGossip(id, self(), List.of(self), mock(Processor.class), mock(Router.class, RETURNS_MOCKS),
                                 null, mock(ScheduledExecutorService.class));
        var peer = failingPeer();

        assertNull(round(peer));

        verify(peer, times(1)).gossip(any());
        assertEquals(List.of(), sleeps);
    }

    @Test
    public void aFailedPeerCostsNoSleepWithTheDefaultConfiguration() {
        gossip = configured(Config.newBuilder());
        var peer = failingPeer();

        assertNull(round(peer));

        verify(peer, times(1)).gossip(any());
        assertEquals(List.of(), sleeps);
    }

    @Test
    public void theConfiguredRetriesAndBackoffAreUsed() {
        gossip = configured(Config.newBuilder().setGossipRetryLimit(2).setGossipBaseBackoffMs(70));
        var peer = failingPeer();

        assertNull(round(peer));

        verify(peer, times(3)).gossip(any());
        assertEquals(List.of(70L, 140L), sleeps);
    }

    @Test
    public void theRetryLimitMayBeZeroAndNotLess() {
        var config = Config.newBuilder().setnProc((short) 4);
        assertEquals(0, config.setGossipRetryLimit(0).build().gossipRetryLimit());
        assertThrows(IllegalArgumentException.class, () -> config.setGossipRetryLimit(-1).build());
    }

    private ChRbcGossip configured(Config.Builder config) {
        return new ChRbcGossip(id, self(), List.of(self), mock(Processor.class), mock(Router.class, RETURNS_MOCKS), null,
                               mock(ScheduledExecutorService.class), config.setnProc((short) 4).build());
    }

    private Gossiper failingPeer() {
        var peer = mock(Gossiper.class);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(DigestAlgorithm.DEFAULT.digest("silent"));
        when(peer.getMember()).thenReturn(member);
        when(peer.gossip(any())).thenThrow(Status.NOT_FOUND.asRuntimeException());
        return peer;
    }

    private Object round(Gossiper peer) {
        // the scheduler never runs anything: the round below is the only one
        gossip.start(Duration.ofSeconds(1));
        gossip.setSleeper(sleeps::add);
        return gossip.gossipRound(peer);
    }

    private SigningMember self() {
        when(self.getId()).thenReturn(DigestAlgorithm.DEFAULT.digest("self"));
        return self;
    }
}
