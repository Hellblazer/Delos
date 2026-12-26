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
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.MissingEventException;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import com.hellblazer.delos.utils.Utils;
import org.h2.jdbcx.JdbcConnectionPool;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whoever appends an event learns that the replicas refuse it
 *
 * @author hal.hildebrand
 */
public class RefusedEventTest extends AbstractDhtTest {
    private final Set<KerlDHT>  failed  = ConcurrentHashMap.newKeySet();
    private final Set<KerlDHT>  stored  = ConcurrentHashMap.newKeySet();
    private final Set<KerlDHT>  failing = ConcurrentHashMap.newKeySet();
    private final AtomicInteger refused = new AtomicInteger();
    private final AtomicInteger without = new AtomicInteger();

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

    /**
     * Someone else has the current key, and all replicas have what it wrote. The owner rotates, and its own interactions
     * come with the rotation to each of them.
     */
    @Test
    public void aRotationBringsTheInteractionsOfItsOwner() throws Exception {
        var dht = dhts.firstEntry().getValue();
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var keys = new MemKeyStore();
        var entropy = SecureRandom.getInstanceStrong();
        var owner = new StereotomyImpl(keys, source, entropy).newIdentifier();
        var identifier = owner.getIdentifier();
        var inception = source.getKeyEvent(owner.getCoordinates());
        var key = keys.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        owner.seal(InteractionSpecification.newBuilder());
        owner.seal(InteractionSpecification.newBuilder());
        var own = source.kerl(identifier).stream().map(e -> e.event().toKeyEvent_()).toList();

        dht.append(inception.toKeyEvent_());
        var previous = inception;
        for (int i = 0; i < 3; i++) {
            previous = ProtobufEventFactory.INSTANCE.interaction(
            InteractionSpecification.newBuilder()
                                    .setPriorEventDigest(previous.hash(DigestAlgorithm.DEFAULT))
                                    .setLastEvent(previous.getCoordinates())
                                    .setIdentifier(identifier)
                                    .addAllSeals(List.of(EventSeal.construct(identifier, inception.hash(
                                    DigestAlgorithm.DEFAULT), i)))
                                    .setSigner(new Signer.SignerImpl(key.getPrivate(), ULong.MIN))
                                    .build());
            dht.append(previous.toKeyEvent_());
        }

        new StereotomyImpl(keys, dht.asKERL(), entropy).controlOf(identifier).rotate();

        // what each of them reads from the others: ReconciliationTest has the stores
        for (var d : dhts.values()) {
            var events = d.getKERL(identifier.toIdent()).getEventsList();
            assertEquals(4, events.size());
            assertEquals(own, events.subList(0, 3)
                                    .stream()
                                    .map(e -> ProtobufEventFactory.from(e).event().toKeyEvent_())
                                    .toList());
            assertTrue(events.getLast().hasRotation());
        }
    }

    /**
     * One replica has another event in the place of the one before, and refuses. The others lack that one, and do not. So
     * the event is not stored, and not refused for good.
     */
    @Test
    public void aRefusalIsNoMajority() throws Exception {
        var dht = dhts.firstEntry().getValue();
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var keys = new MemKeyStore();
        var owner = new StereotomyImpl(keys, source, SecureRandom.getInstanceStrong()).newIdentifier();
        var identifier = owner.getIdentifier();
        var inception = source.getKeyEvent(owner.getCoordinates());
        var key = keys.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        var other = ProtobufEventFactory.INSTANCE.interaction(
        InteractionSpecification.newBuilder()
                                .setPriorEventDigest(inception.hash(DigestAlgorithm.DEFAULT))
                                .setLastEvent(inception.getCoordinates())
                                .setIdentifier(identifier)
                                .addAllSeals(List.of(EventSeal.construct(identifier, inception.hash(
                                DigestAlgorithm.DEFAULT), 0)))
                                .setSigner(new Signer.SignerImpl(key.getPrivate(), ULong.MIN))
                                .build());
        owner.seal(InteractionSpecification.newBuilder());
        owner.seal(InteractionSpecification.newBuilder());
        var placement = DigestAlgorithm.DEFAULT.digest(identifier.toIdent().toByteString());
        var replicas = context.bftSubset(placement).stream().map(m -> dhts.get((SigningMember) m)).toList();
        dht.append(inception.toKeyEvent_());
        assertTrue(Utils.waitForCondition(10_000, () -> stored.size() == replicas.size()));

        stored.clear();
        failing.addAll(replicas.subList(1, replicas.size()));
        assertNull(dht.asKERL().append(other));
        // the answer may be there before all replicas have been asked
        assertTrue(Utils.waitForCondition(10_000, () -> stored.size() + failed.size() == replicas.size()));
        failing.clear();
        refused.set(0);
        without.set(0);

        assertNull(dht.asKERL().append(source.getKeyEvent(owner.getCoordinates())));
        assertTrue(Utils.waitForCondition(10_000, () -> refused.get() + without.get() == replicas.size()),
                   "refused: " + refused.get() + " without the event before: " + without.get());
        assertEquals(1, refused.get());
    }

    /** Count what the replicas answer to appends, and let some have no storage */
    @Override
    protected BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap() {
        return (dht, kerl) -> (KERL.AppendKERL) Proxy.newProxyInstance(
        KERL.AppendKERL.class.getClassLoader(), new Class<?>[] { KERL.AppendKERL.class }, (_, method, args) -> {
            var append = method.getName().equals("append");
            if (append && failing.contains(dht)) {
                failed.add(dht);
                throw new IllegalStateException("no storage");
            }
            try {
                var answer = method.invoke(kerl, args);
                if (append) {
                    stored.add(dht);
                }
                return answer;
            } catch (InvocationTargetException e) {
                if (append && e.getCause() instanceof InvalidKeyEventException) {
                    refused.incrementAndGet();
                } else if (append && e.getCause() instanceof MissingEventException) {
                    without.incrementAndGet(); // the replica answers that it has no state
                }
                throw e.getCause();
            }
        });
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
