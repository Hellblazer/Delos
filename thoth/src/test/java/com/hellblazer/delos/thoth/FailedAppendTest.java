/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import java.util.List;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** What the members of the DHT did not store is not taken for stored, and what they did store can be found */
public class FailedAppendTest {
    private final AtomicBoolean      failing = new AtomicBoolean();
    private       KerlDHT            dht;
    private       SecureRandom       entropy;
    private       JdbcConnectionPool pool;
    private       Router             router;

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var member = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
        DynamicContext<Member> context = DynamicContext.<Member>newBuilder().setCardinality(5).build();
        context.activate(member);
        pool = JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), "", "");
        pool.setMaxConnections(10);
        router = new LocalServer(UUID.randomUUID().toString(), member).router(
        ServerConnectionCache.newBuilder().setTarget(2));
        router.start();
        dht = new KerlDHT(Duration.ofMillis(5), context, member, (_, kerl) -> {
            if (failing.get()) {
                throw new IllegalStateException("no storage");
            }
            return kerl;
        }, pool, DigestAlgorithm.DEFAULT, router, Duration.ofSeconds(2), 0.0125, null);
        dht.start(Duration.ofSeconds(120));
    }

    @AfterEach
    public void after() {
        if (dht != null) {
            dht.stop();
        }
        if (router != null) {
            router.close(Duration.ofSeconds(0));
        }
        if (pool != null) {
            pool.dispose();
        }
    }

    /** The key it replaces is deleted once the rotation is stored, and is still needed if it is not */
    @Test
    public void aRotationThatIsNotStoredIsNotCommitted() {
        KERL.AppendKERL kerl = dht.asKERL();
        var keys = new MemKeyStore();
        var stereotomy = new StereotomyImpl(keys, kerl, entropy);
        var controller = stereotomy.newIdentifier();
        var inception = stereotomy.newDelegatedIdentifier(controller.getIdentifier(),
                                                          IdentifierSpecification.newBuilder());
        var commitment = commitment(inception, controller);

        failing.set(true);
        assertThrows(IllegalStateException.class, () -> stereotomy.commit(inception, commitment));
        failing.set(false);
        var delegated = stereotomy.commit(inception, commitment);
        var key = KeyCoordinates.of((EstablishmentEvent) kerl.getKeyEvent(delegated.getLastEstablishmentEvent()), 0);
        assertTrue(keys.getKey(key).isPresent());

        var rotation = delegated.delegateRotate(RotationSpecification.newBuilder());
        var endorsed = commitment(rotation, controller);
        failing.set(true);
        assertThrows(IllegalStateException.class, () -> delegated.commit(rotation, endorsed));
        assertTrue(keys.getKey(key).isPresent(), "the current key is gone");

        failing.set(false);
        assertNull(kerl.getKeyEvent(rotation.getCoordinates()));
        delegated.commit(rotation, endorsed);
        assertNotNull(kerl.getKeyEvent(rotation.getCoordinates()));
        assertEquals(rotation.getCoordinates(), delegated.getCoordinates());
        assertTrue(keys.getKey(key).isEmpty());
    }

    private static AttachmentEvent commitment(KeyEvent event, ControlledIdentifier<?> delegator) {
        var sealing = delegator.seal(InteractionSpecification.newBuilder()
                                                             .addAllSeals(List.of(Seal.EventSeal.construct(
                                                             event.getIdentifier(), event.hash(DigestAlgorithm.DEFAULT),
                                                             event.getSequenceNumber().longValue()))));
        return ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(
        Seal.EventSeal.construct(sealing.getIdentifier(), sealing.getDigest(),
                                 sealing.getSequenceNumber().longValue())));
    }

    /**
     * Waiting for a second connection while holding one would let as many appends as the pool has stop each other
     */
    @Test
    public void anAppendNeedsOneConnection() throws Exception {
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var identifier = new StereotomyImpl(new MemKeyStore(), source, entropy).newIdentifier();
        pool.setMaxConnections(1);
        pool.setLoginTimeout(1);

        assertNotNull(dht.asKERL().append(source.getKeyEvent(identifier.getCoordinates())));
    }
}
