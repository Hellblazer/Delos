/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.stereotomy.DelegatedKERL;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachmentAndValidations_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.event.proto.Validation_;
import com.hellblazer.delos.stereotomy.event.proto.Validations;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import org.joou.ULong;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What one member sends another so that both hold the same key logs */
public class KerlSpaceReconcileTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private final List<Node> nodes = new ArrayList<>();
    private       SecureRandom entropy;

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
    }

    @AfterEach
    public void after() {
        nodes.forEach(n -> n.pool.dispose());
        nodes.clear();
    }

    /** The filter of what a member holds is sized by its events, not by the identifiers they belong to */
    @Test
    public void aLongLogDoesNotBlindTheFilter() throws Exception {
        var node = node();
        node.hold(log(800));

        BloomFilter<Digest> have = BloomFilter.from(node.have(42, 0.00125));
        var claimed = 0;
        for (int i = 0; i < 2000; i++) {
            if (have.contains(ALGORITHM.digest("an event it lacks " + i))) {
                claimed++;
            }
        }
        assertTrue(claimed < 40, "claims to have %s of 2000 events that it lacks".formatted(claimed));
    }

    /** A message that the store cannot take whole must not stop those after it */
    @Test
    public void aBadMessageDoesNotStopLaterOnes() throws Exception {
        var node = node();
        var bad = log(1).getFirst();
        var one = Validation_.newBuilder()
                             .setValidator(validator().toEventCoords())
                             .setSignature(signature().toSig())
                             .build();
        var twice = Validations.newBuilder()
                               .setCoordinates(bad.getCoordinates().toEventCoords())
                               .addValidations(one)
                               .addValidations(one)
                               .build();
        node.take(List.of(item(bad).toBuilder().setValidations(twice).build()));

        var good = log(3);
        node.take(good.stream().map(this::item).toList());
        node.holds(good);
    }

    /** An item that cannot be read is dropped, and the rest of the message is taken */
    @Test
    public void anUnreadableItemDoesNotHoldBackTheOthers() throws Exception {
        var node = node();
        var good = log(3);
        var items = new ArrayList<KeyEventWithAttachmentAndValidations_>();
        items.add(KeyEventWithAttachmentAndValidations_.getDefaultInstance());
        items.add(item(good.get(0)).toBuilder()
                                   .setValidations(Validations.newBuilder()
                                                              .addValidations(Validation_.getDefaultInstance()))
                                   .build());
        items.add(item(good.get(1)));
        items.add(KeyEventWithAttachmentAndValidations_.newBuilder()
                                                       .setEvent(KeyEvent_.getDefaultInstance())
                                                       .build());
        items.add(item(good.get(2)));
        node.take(items);
        node.holds(good);
    }

    /** An event that the log fails to take, for whatever reason, does not hold back the others */
    @Test
    public void anEventThatCannotBeStoredDoesNotHoldBackTheOthers() throws Exception {
        var node = node();
        var refused = log(1).getFirst();
        var good = log(3);
        node.refuse = e -> e.getIdentifier().equals(refused.getIdentifier());

        node.take(List.of(item(refused), item(good.get(0))));
        node.take(List.of(item(good.get(1)), item(good.get(2))));

        node.holds(good);
        assertNull(node.kerl.getKeyEvent(refused.getCoordinates()));
    }

    /** Events that arrive before the ones they follow wait for them, and are then applied together */
    @Test
    public void eventsThatArriveAheadWaitForTheirPredecessor() throws Exception {
        var node = node();
        var events = log(10);
        node.take(events.subList(5, 10).stream().map(this::item).toList());
        node.take(events.subList(0, 5).stream().map(this::item).toList());
        node.holds(events);
    }

    /** What waits for a predecessor that never comes is bounded */
    @Test
    public void whatWaitsForItsPredecessorIsBounded() throws Exception {
        var node = node();
        var events = log(2200);
        node.take(events.subList(1, 2200).stream().map(this::item).toList());
        assertEquals(2048, node.waiting());
    }

    /** A committee of validators signs one event */
    @Test
    public void manyValidatorsOfOneEventAreCopied() throws Exception {
        var source = node();
        var replica = node();
        var event = log(1).getFirst();
        source.hold(List.of(event));
        var validations = new LinkedHashMap<EventCoordinates, JohnHancock>();
        for (int i = 0; i < 40; i++) {
            validations.put(validator(), signature());
        }
        source.kerl.appendValidations(event.getCoordinates(), validations);

        converge(source, replica);

        assertSame(source, replica, List.of(event));
    }

    /** Every member ends with the validations and endorsements of every event, not only of the first */
    @Test
    public void validationsAndEndorsementsAreCopiedWithTheirEvents() throws Exception {
        var source = node();
        var replica = node();
        var events = rotations(20);
        source.hold(events);
        events.forEach(e -> endorseAndValidate(source, e));

        var rounds = converge(source, replica);

        assertSame(source, replica, events);
        assertTrue(rounds <= 3, "%s rounds".formatted(rounds));
    }

    /** What is added to an event after a member has the event still reaches that member */
    @Test
    public void whatIsAddedToAnEventLaterIsCopiedToo() throws Exception {
        var source = node();
        var replica = node();
        var events = rotations(3);
        source.hold(events);
        replica.hold(events);
        events.forEach(e -> endorseAndValidate(source, e));

        converge(source, replica);

        assertSame(source, replica, events);
    }

    /** A member that lacks many events is not sent them two at a time */
    @Test
    public void aLongLogIsCopiedInAFewRounds() throws Exception {
        var source = node();
        var replica = node();
        var events = log(200);
        source.hold(events);

        var rounds = converge(source, replica);

        replica.holds(events);
        assertTrue(rounds <= 4, "%s rounds".formatted(rounds));
    }

    @ParameterizedTest
    @ValueSource(ints = { 2, 7 })
    public void replicasThatEachHoldAPartEndWithTheSame(int members) throws Exception {
        var logs = List.of(rotations(6), log(12), rotations(3));
        var replicas = new ArrayList<Node>();
        var order = new Random(0x1638);
        for (int i = 0; i < members; i++) {
            replicas.add(node());
        }
        var validator = validator();
        var validation = signature();
        var endorsement = signature();
        for (var events : logs) {
            // every member holds a log up to some event, the first one all of it, and some of what belongs to them
            for (int i = 0; i < members; i++) {
                var replica = replicas.get(i);
                var held = events.subList(0, i == 0 ? events.size() : order.nextInt(events.size() + 1));
                replica.hold(held);
                for (var event : held) {
                    if (order.nextBoolean()) {
                        replica.kerl.appendValidations(event.getCoordinates(), Map.of(validator, validation));
                    }
                    if (event instanceof EstablishmentEvent establishment && order.nextBoolean()) {
                        replica.endorse(establishment, endorsement);
                    }
                }
            }
        }

        var quiet = false;
        for (int round = 0; round < 50 && !quiet; round++) {
            var asking = new ArrayList<>(replicas);
            Collections.shuffle(asking, order);
            for (var replica : asking) {
                var others = replicas.stream().filter(r -> r != replica).toList();
                replica.take(others.get(order.nextInt(others.size())).answer(replica.have(order.nextLong(), 0.0125)));
            }
            quiet = true;
            for (var from : replicas) {
                for (var to : replicas) {
                    quiet &= from == to || from.answer(to.have(order.nextLong(), 0.000001)).isEmpty();
                }
            }
        }

        assertTrue(quiet, "the replicas still have things to tell each other");
        for (var events : logs) {
            for (var replica : replicas.subList(1, members)) {
                assertSame(replicas.getFirst(), replica, events);
            }
        }
    }

    /** @return the number of messages the replica took before the source had nothing more for it */
    private int converge(Node source, Node replica) throws Exception {
        for (int round = 0; round < 500; round++) {
            var answer = source.answer(replica.have(round, 0.001));
            if (answer.isEmpty()) {
                return round;
            }
            replica.take(answer);
        }
        throw new AssertionError("the replica never has what the source has");
    }

    private void assertSame(Node source, Node replica, List<KeyEvent> events) {
        var one = new ProtoKERLAdapter(source.kerl);
        var other = new ProtoKERLAdapter(replica.kerl);
        for (var event : events) {
            var coordinates = event.getCoordinates().toEventCoords();
            var at = "at: %s".formatted(event.getSequenceNumber());
            assertEquals(one.getKeyEvent(coordinates), other.getKeyEvent(coordinates), at);
            assertEquals(one.getValidations(coordinates), other.getValidations(coordinates), at);
            assertEquals(one.getAttachment(coordinates), other.getAttachment(coordinates), at);
            assertEquals(one.getKeyState(coordinates), other.getKeyState(coordinates), at);
        }
        var identifier = events.getFirst().getIdentifier().toIdent();
        assertEquals(one.getKERL(identifier), other.getKERL(identifier));
    }

    private void endorseAndValidate(Node node, KeyEvent event) {
        node.kerl.appendValidations(event.getCoordinates(), Map.of(validator(), signature()));
        node.endorse((EstablishmentEvent) event, signature());
    }

    private KeyEventWithAttachmentAndValidations_ item(KeyEvent event) {
        return KeyEventWithAttachmentAndValidations_.newBuilder().setEvent(event.toKeyEvent_()).build();
    }

    private JohnHancock signature() {
        var signer = new Signer.SignerImpl(SignatureAlgorithm.DEFAULT.generateKeyPair(entropy).getPrivate(),
                                           ULong.valueOf(0));
        return signer.sign(ALGORITHM.getOrigin().toDigeste().toByteString());
    }

    private EventCoordinates validator() {
        return log(1).getFirst().getCoordinates();
    }

    /** One identifier's log: its inception and the rotations after it */
    private List<KeyEvent> rotations(int length) {
        var source = new MemKERL(ALGORITHM);
        var identifier = new StereotomyImpl(new MemKeyStore(), source, entropy).newIdentifier();
        var events = new ArrayList<KeyEvent>();
        events.add(source.getKeyEvent(identifier.getCoordinates()));
        for (int i = 1; i < length; i++) {
            identifier.rotate();
            events.add(source.getKeyEvent(identifier.getCoordinates()));
        }
        return events;
    }

    /** One identifier's log: its inception and the interactions after it */
    private List<KeyEvent> log(int length) {
        var source = new MemKERL(ALGORITHM);
        var identifier = new StereotomyImpl(new MemKeyStore(), source, entropy).newIdentifier();
        var events = new ArrayList<KeyEvent>();
        events.add(source.getKeyEvent(identifier.getCoordinates()));
        for (int i = 1; i < length; i++) {
            identifier.seal(InteractionSpecification.newBuilder());
            events.add(source.getKeyEvent(identifier.getCoordinates()));
        }
        return events;
    }

    private Node node() throws Exception {
        var node = new Node();
        nodes.add(node);
        return node;
    }

    private static class Node {
        private final JdbcConnectionPool pool;
        private final CachingKERL        kerl;
        private final KerlSpace          space;
        private final UniKERLDirectPooled direct;
        private       Predicate<KeyEvent> refuse = _ -> false;

        private Node() throws Exception {
            pool = JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), "", "");
            try (var connection = pool.getConnection()) {
                var database = new H2Database();
                database.setConnection(new JdbcConnection(connection));
                try (var liquibase = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(),
                                                   database)) {
                    liquibase.update((String) null);
                }
            }
            direct = new UniKERLDirectPooled(pool, ALGORITHM);
            kerl = new CachingKERL(f -> {
                try (var k = direct.create()) {
                    return f.apply(refusing(k));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            space = new KerlSpace(pool, ALGORITHM.getOrigin(), ALGORITHM);
        }

        private Biff have(long seed, double fpr) {
            return space.populate(seed, _ -> true, fpr);
        }

        private void endorse(EstablishmentEvent event, JohnHancock signature) {
            kerl.append(List.of(
            ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(Map.of(0, signature)))));
        }

        private void hold(List<KeyEvent> events) {
            events.forEach(kerl::append);
        }

        /** As a log does that runs out of connections */
        private KERL.AppendKERL refusing(KERL.AppendKERL log) {
            return new DelegatedKERL(log) {
                @Override
                public KeyState append(KeyEvent event) {
                    check(event);
                    return super.append(event);
                }

                @Override
                public List<KeyState> append(KeyEvent... events) {
                    for (var event : events) {
                        check(event);
                    }
                    return super.append(events);
                }

                @Override
                public List<KeyState> append(List<KeyEvent> events,
                                             List<com.hellblazer.delos.stereotomy.event.AttachmentEvent> attachments) {
                    events.forEach(this::check);
                    return super.append(events, attachments);
                }

                private void check(KeyEvent event) {
                    if (refuse.test(event)) {
                        throw new IllegalStateException("not stored: " + event.getCoordinates());
                    }
                }
            };
        }

        private List<KeyEventWithAttachmentAndValidations_> answer(Biff have) throws Exception {
            try (var k = direct.create()) {
                return space.reconcile(have, _ -> true, k).build().getEventsList();
            }
        }

        private void take(List<KeyEventWithAttachmentAndValidations_> items) {
            try {
                space.update(items, kerl);
            } catch (RuntimeException e) {
                // what matters is what the log holds afterwards
                LoggerFactory.getLogger(KerlSpaceReconcileTest.class).warn("Message not taken", e);
            }
        }

        private int waiting() throws Exception {
            try (var connection = pool.getConnection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("select count(*) from thoth.pending")) {
                rows.next();
                return rows.getInt(1);
            }
        }

        private void holds(List<KeyEvent> events) {
            events.forEach(e -> assertNotNull(kerl.getKeyEvent(e.getCoordinates()),
                                              "lacks: %s".formatted(e.getCoordinates())));
        }
    }
}
