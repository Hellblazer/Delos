/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.concurrent.ConcurrentSkipListMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whoever appends an event learns that the replicas refuse it
 *
 * @author hal.hildebrand
 */
public class RefusedEventTest extends AbstractDhtTest {

    @BeforeEach
    public void start() {
        // once the group is complete, so that all of them pick the same replicas
        for (var member : identities.keySet()) {
            var pool = JdbcConnectionPool.create(
            String.format("jdbc:h2:mem:%s-%s;DB_CLOSE_ON_EXIT=FALSE", member.getId(), prefix), "", "");
            pool.setMaxConnections(10);
            dhts.put(member, new KerlDHT(Duration.ofMillis(5), context, member, wrap(), pool, DigestAlgorithm.DEFAULT,
                                         routers.get(member), Duration.ofSeconds(10), 0.0125, null));
        }
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(d -> d.start(Duration.ofSeconds(600)));
    }

    @Override
    protected void instantiate(SigningMember member, DynamicContext<Member> context,
                               ConcurrentSkipListMap<Digest, Member> serverMembers) {
        context.activate(member);
        routers.put(member, new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(2)));
    }

    /** A rotation that no replica will ever take must not stand in the way of all that follows */
    @Test
    public void aRefusedRotationIsGivenUp() throws Exception {
        var log = dhts.firstEntry().getValue().asKERL();
        var keys = new MemKeyStore();
        var stereotomy = new StereotomyImpl(keys, log, SecureRandom.getInstanceStrong());
        var identifier = stereotomy.newIdentifier();

        // there are no witnesses that could meet it
        assertThrows(InvalidKeyEventException.class,
                     () -> identifier.rotate(RotationSpecification.newBuilder().setWitnessThreshold(3)));
        assertTrue(keys.getUnconfirmed(identifier.getIdentifier()).isEmpty(), "still tried");

        identifier.seal(InteractionSpecification.newBuilder());
        identifier.rotate();
        assertEquals(2, log.getKeyState(identifier.getIdentifier()).getSequenceNumber().intValue());
    }

    /** All replicas get the log that is appended, not only the member that appends it */
    @Test
    public void aLogIsStoredByTheReplicas() throws Exception {
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var identifier = new StereotomyImpl(new MemKeyStore(), source, SecureRandom.getInstanceStrong()).newIdentifier();
        identifier.rotate();
        var ident = identifier.getIdentifier().toIdent();
        var kerl = new ProtoKERLAdapter(source).getKERL(ident);

        var states = dhts.firstEntry().getValue().append(kerl);
        assertEquals(2, states.size());
        assertEquals(identifier.getCoordinates().toEventCoords(), states.getLast().getCoordinates());
        for (var dht : dhts.values()) {
            assertEquals(2, dht.getKERL(ident).getEventsCount());
        }
    }
}
