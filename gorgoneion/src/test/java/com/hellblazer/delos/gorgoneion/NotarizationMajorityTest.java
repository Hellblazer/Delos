/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.gorgoneion;

import com.google.protobuf.Any;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.gorgoneion.comm.endorsement.*;
import com.hellblazer.delos.gorgoneion.proto.Notarization;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventObserver;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A notarization is accepted only when a majority of distinct members validated it
 *
 * @author hal.hildebrand
 */
public class NotarizationMajorityTest {
    private static final int CARDINALITY = 5;

    private final List<ControlledIdentifierMember> members   = new ArrayList<>();
    private final List<ControlledIdentifierMember> strangers = new ArrayList<>();
    private final AtomicInteger                    published = new AtomicInteger();
    private       ControlledIdentifierMember       client;
    private       Endorsement                      endorsement;
    private       Gorgoneion                       gorgoneion;
    private       int                              majority;
    private       Router                           clientRouter;
    private       Router                           serverRouter;

    @AfterEach
    public void after() {
        gorgoneion.close();
        clientRouter.close(Duration.ofSeconds(1));
        serverRouter.close(Duration.ofSeconds(1));
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        DynamicContext<Member> context = DynamicContext.newBuilder().setCardinality(CARDINALITY).build();
        for (int i = 0; i < CARDINALITY; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            context.activate(members.getLast());
            strangers.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        majority = context.majority();
        assertTrue(majority > 1, "a majority of one proves nothing");
        client = new ControlledIdentifierMember(stereotomy.newIdentifier());

        var prefix = UUID.randomUUID().toString();
        var server = members.getFirst();
        serverRouter = new LocalServer(prefix, server).router(ServerConnectionCache.newBuilder());
        clientRouter = new LocalServer(prefix, client).router(ServerConnectionCache.newBuilder());
        var observer = new ProtoEventObserver() {
            @Override
            public void publish(KERL_ kerl, List<Validations> validations) {
                published.incrementAndGet();
            }

            @Override
            public void publishAttachments(List<AttachmentEvent> attachments) {
            }

            @Override
            public void publishEvents(List<KeyEvent_> events, List<Validations> validations) {
            }
        };
        gorgoneion = new Gorgoneion(t -> true, (c, v) -> Any.getDefaultInstance(),
                                    Parameters.newBuilder().setKerl(kerl).build(), server, context, observer,
                                    serverRouter, null);
        EndorsementService none = null;
        var comms = clientRouter.create(client, context.getId(), none, ":endorsement",
                                        r -> new EndorsementServer(clientRouter.getClientIdentityProvider(), r, null),
                                        EndorsementClient.getCreate(null),
                                        Endorsement.getLocalLoopback(client, none));
        serverRouter.start();
        clientRouter.start();
        endorsement = comms.connect(server);
    }

    @Test
    public void majorityOfMembersIsAccepted() {
        enroll(members.subList(0, majority));
        assertEquals(1, published.get());
    }

    @Test
    public void repeatedValidatorCountsOnce() {
        refused(Collections.nCopies(majority, members.getLast()));
    }

    @Test
    public void strangersDoNotCount() {
        refused(strangers.subList(0, majority));
    }

    private void enroll(List<ControlledIdentifierMember> validators) {
        var kerl = client.kerl();
        var event = ((InceptionEvent) ProtobufEventFactory.from(kerl.getEvents(0)).event()).toKeyEvent_();
        var validations = Validations.newBuilder();
        for (var validator : validators) {
            validations.addValidations(Validation_.newBuilder()
                                                  .setValidator(
                                                  validator.getIdentifier().getCoordinates().toEventCoords())
                                                  .setSignature(validator.sign(event.toByteString()).toSig()));
        }
        endorsement.enroll(Notarization.newBuilder().setKerl(kerl).setValidations(validations).build(),
                           Duration.ofSeconds(10));
    }

    private void refused(List<ControlledIdentifierMember> validators) {
        assertThrows(StatusRuntimeException.class, () -> enroll(validators));
        assertEquals(0, published.get());
    }
}
