/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.memberships;

import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.Processor;
import com.hellblazer.delos.ethereal.memberships.comm.Gossiper;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.membership.SigningMember;
import io.grpc.CallOptions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * How long a gossip call may take is a setting
 *
 * @author hal.hildebrand
 */
public class GossipCallTimeoutTest {

    @Test
    public void aCallTakesAsLongAsConfigured() {
        var limit = limit(config().setGossipCallTimeoutMs(60_000));
        assertTrue(limit > 50_000 && limit <= 60_000, "limit: " + limit);
    }

    @Test
    public void aCallTakesTenSecondsByDefault() {
        var limit = limit(config());
        assertTrue(limit > 5_000 && limit <= 10_000, "limit: " + limit);
    }

    @Test
    public void refusesWhatIsOutOfRange() {
        assertThrows(IllegalArgumentException.class, () -> config().setGossipCallTimeoutMs(99).build());
        assertThrows(IllegalArgumentException.class, () -> config().setGossipCallTimeoutMs(300_001).build());
        assertEquals(100, config().setGossipCallTimeoutMs(100).build().gossipCallTimeoutMs());
        assertEquals(300_000, config().setGossipCallTimeoutMs(300_000).build().gossipCallTimeoutMs());
    }

    private static Config.Builder config() {
        return Config.newBuilder().setnProc((short) 4).setSigner(mock(Signer.class));
    }

    @SuppressWarnings("unchecked")
    private static long limit(Config.Builder config) {
        var self = mock(SigningMember.class);
        when(self.getId()).thenReturn(DigestAlgorithm.DEFAULT.getOrigin());
        var router = mock(Router.class, RETURNS_MOCKS);
        new ChRbcGossip(DigestAlgorithm.DEFAULT.getOrigin(), self, List.of(self), mock(Processor.class), router, null,
                        mock(ScheduledExecutorService.class), config.build());
        ArgumentCaptor<CreateClientCommunications<Gossiper>> clients = ArgumentCaptor.forClass(
        CreateClientCommunications.class);
        verify(router).create(any(), any(), any(), any(), any(), clients.capture(), any(Gossiper.class));
        return limitOf(channel -> clients.getValue().create(channel).gossip(Gossip.getDefaultInstance()));
    }

    /** @return the milliseconds that the call may take, as the channel sees it */
    private static long limitOf(Consumer<ManagedServerChannel> call) {
        var channel = mock(ManagedServerChannel.class, CALLS_REAL_METHODS);
        var options = new AtomicReference<CallOptions>();
        doAnswer(i -> {
            options.set(i.getArgument(1));
            throw new IllegalStateException("not connected");
        }).when(channel).newCall(any(), any());
        assertThrows(IllegalStateException.class, () -> call.accept(channel));
        return options.get().getDeadline().timeRemaining(TimeUnit.MILLISECONDS);
    }
}
