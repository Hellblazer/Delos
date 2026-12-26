/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.demesnes;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.model.demesnes.comm.DemesneKERLServer;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.CommonKERLClient;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.KERLAdapter;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KERLServiceGrpc;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a subdomain gets from the log of the process
 *
 * @author hal.hildebrand
 */
public class DemesneKERLServerTest {
    private volatile RuntimeException failure;
    private          KeyEvent         event;
    private          Server           server;
    private          ManagedChannel   channel;
    private          KERLAdapter      service;

    @AfterEach
    public void after() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var own = new MemKERL(DigestAlgorithm.DEFAULT);
        event = own.getKeyEvent(new StereotomyImpl(new MemKeyStore(), own, entropy).newIdentifier().getCoordinates());
        var log = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                throw failure;
            }

            @Override
            public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
                throw failure;
            }
        };
        var name = UUID.randomUUID().toString();
        server = InProcessServerBuilder.forName(name)
                                       .addService(new DemesneKERLServer(new ProtoKERLAdapter(log), null))
                                       .build()
                                       .start();
        channel = InProcessChannelBuilder.forName(name).build();
        service = new KERLAdapter(new CommonKERLClient(KERLServiceGrpc.newBlockingStub(channel), null),
                                  DigestAlgorithm.DEFAULT);
    }

    /** Else the subdomain takes the event for one that may be appended, and tries it again for good */
    @Test
    public void aRefusalArrivesAsOne() {
        failure = new InvalidKeyEventException("refused here");
        assertEquals("refused here",
                     assertThrows(InvalidKeyEventException.class, () -> service.append(event)).getMessage());
        assertThrows(InvalidKeyEventException.class, () -> service.append(List.of(event), List.of()));

        failure = new IllegalStateException("not now");
        assertThrows(StatusRuntimeException.class, () -> service.append(event));
    }

    @Test
    public void theStateAtUnknownCoordinatesIsAnsweredOnce() {
        assertNull(service.getKeyState(event.getCoordinates()));
    }
}
