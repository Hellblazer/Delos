/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import java.util.Optional;
import java.util.concurrent.Executors;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachments;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import java.util.function.Supplier;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachmentAndValidations_;
import java.time.Duration;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.StereotomyKeyStore;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import com.hellblazer.delos.thoth.proto.Position;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbcx.JdbcConnectionPool;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

public class DelegationForkTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private static SecureRandom entropy(int seed) throws Exception {
        var e = SecureRandom.getInstance("SHA1PRNG");
        e.setSeed(new byte[] { (byte) seed });
        return e;
    }

    private record Node(CachingKERL kerl, KerlSpace space) {
    }

    private static Node node() throws Exception {
        var pool = JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), "", "");
        try (var c = pool.getConnection()) {
            var database = new H2Database();
            database.setConnection(new JdbcConnection(c));
            try (var l = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(), database)) {
                l.update((String) null);
            }
        }
        var direct = new UniKERLDirectPooled(pool, ALGORITHM, Delegations.SAME_LOG);
        var kerl = new CachingKERL(f -> {
            try (var k = direct.create()) {
                return f.apply(k);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        return new Node(kerl, new KerlSpace(pool, ALGORITHM.getOrigin(), ALGORITHM));
    }

    private static InteractionSpecification.Builder seals(KeyEvent e) {
        return InteractionSpecification.newBuilder()
                                       .addAllSeals(List.of((Seal) Seal.EventSeal.construct(e.getIdentifier(),
                                                                                            e.hash(ALGORITHM),
                                                                                            e.getSequenceNumber()
                                                                                             .longValue())));
    }

    private static List<KeyEvent> events(KERL kerl, Identifier identifier) {
        var events = new ArrayList<KeyEvent>();
        for (long s = 0; kerl.getKeyState(identifier, ULong.valueOf(s)) != null; s++) {
            events.add(kerl.getKeyEvent(kerl.getKeyState(identifier, ULong.valueOf(s)).getCoordinates()));
        }
        return events;
    }

    private static void copy(KERL from, KERL.AppendKERL to, Identifier identifier) {
        var events = events(from, identifier);
        var has = 0;
        while (has < events.size()) {
            var state = to.getKeyState(identifier, ULong.valueOf(has));
            if (state == null || !state.getDigest().equals(events.get(has).hash(ALGORITHM))) {
                break;
            }
            has++;
        }
        if (has < events.size()) {
            to.append(events.subList(has, events.size()), Collections.emptyList());
        }
    }

    private static MemKeyStore stolen(StereotomyKeyStore keys, KERL log, Identifier identifier) {
        var establishment = (EstablishmentEvent) log.getKeyEvent(
        log.getKeyState(identifier).getLastEstablishmentEvent());
        var at = KeyCoordinates.of(establishment, 0);
        var stolen = new MemKeyStore();
        stolen.storeKey(at, keys.getKey(at).orElseThrow());
        stolen.storeNextKey(at, keys.getNextKey(at).orElseThrow());
        keys.getInteractions(identifier).forEach(stolen::storeInteraction);
        return stolen;
    }

    private static DelegatedRotationEvent falseRotation(StereotomyKeyStore keys, KERL log,
                                                        ControlledIdentifier<?> delegator,
                                                        ControlledIdentifier<?> delegate, int seed) throws Exception {
        var thiefLog = new MemKERL(ALGORITHM);
        copy(log, thiefLog, delegator.getIdentifier());
        copy(log, thiefLog, delegate.getIdentifier());
        var thief = new StereotomyImpl(stolen(keys, log, delegate.getIdentifier()), thiefLog, entropy(seed)).controlOf(
        (SelfAddressingIdentifier) delegate.getIdentifier());
        return thief.delegateRotate(RotationSpecification.newBuilder());
    }

    private static void gossip(Node from, Node to) {
        for (int round = 0; round < 5; round++) {
            var holdings = to.space().populate(round * 7919L + 1, Position.getDefaultInstance(), _ -> true, 0.00125);
            var update = from.space().reconcile(holdings, _ -> true);
            if (update.getEventsCount() > 0) {
                to.space().update(update.getEventsList(), to.kerl());
            }
        }
    }

    /**
     * The delegator seals two false rotations of its delegate; the sender has one, the receiver the other. Then it seals
     * the owner's own, which is sealed last and so must win everywhere.
     */
    private void probe(boolean senderHadTheFirst) throws Exception {
        var keys = new MemKeyStore();
        var log = new MemKERL(ALGORITHM);
        var delegator = new StereotomyImpl(keys, log, entropy(1)).newIdentifier();
        var delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        var sender = node();
        var receiver = node();
        for (var n : List.of(sender, receiver)) {
            copy(log, n.kerl(), delegator.getIdentifier());
            copy(log, n.kerl(), delegate.getIdentifier());
        }
        var x = falseRotation(keys, log, delegator, delegate, 3);
        var y = falseRotation(keys, log, delegator, delegate, 4);
        assertNotEquals(x.hash(ALGORITHM), y.hash(ALGORITHM));
        delegator.seal(seals(x));
        delegator.seal(seals(y));
        for (var n : List.of(sender, receiver)) {
            copy(log, n.kerl(), delegator.getIdentifier());
        }
        if (senderHadTheFirst) {
            sender.kerl().append(x);
        }
        receiver.kerl().append(y);

        delegate.seal(InteractionSpecification.newBuilder());
        var own = delegate.delegateRotate(RotationSpecification.newBuilder());
        delegator.seal(seals(own));
        for (var n : List.of(sender, receiver)) {
            copy(log, n.kerl(), delegator.getIdentifier());
        }
        var brought = events(log, delegate.getIdentifier());
        brought.removeFirst();
        brought.add(own);
        sender.kerl().append(brought, Collections.emptyList());
        assertEquals(own.hash(ALGORITHM), sender.kerl()
                                                                                 .getKeyState(delegate.getIdentifier())
                                                                                 .getDigest());
        gossip(sender, receiver);
        assertEquals(own.hash(ALGORITHM), receiver.kerl()
                                                                                   .getKeyState(
                                                                                   delegate.getIdentifier())
                                                                                   .getDigest());
    }

    /**
     * A thief of the delegator's key seals two false rotations; each replica has one. The delegator rotates, so both
     * seals are gone, and seals the owner's rotation. This is the recovery that the change is for.
     */
    @Test
    public void afterTheDelegatorTookTheSealsOut() throws Exception {
        var keys = new MemKeyStore();
        var log = new MemKERL(ALGORITHM);
        var delegator = new StereotomyImpl(keys, log, entropy(1)).newIdentifier();
        var delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        var sender = node();
        var receiver = node();
        for (var n : List.of(sender, receiver)) {
            copy(log, n.kerl(), delegator.getIdentifier());
            copy(log, n.kerl(), delegate.getIdentifier());
        }
        var x = falseRotation(keys, log, delegator, delegate, 3);
        var y = falseRotation(keys, log, delegator, delegate, 4);
        var forgerLog = new MemKERL(ALGORITHM);
        copy(log, forgerLog, delegator.getIdentifier());
        var forger = new StereotomyImpl(stolen(keys, log, delegator.getIdentifier()), forgerLog, entropy(5)).controlOf(
        (SelfAddressingIdentifier) delegator.getIdentifier());
        forger.seal(seals(x));
        forger.seal(seals(y));
        for (var n : List.of(sender, receiver)) {
            copy(forgerLog, n.kerl(), delegator.getIdentifier());
        }
        sender.kerl().append(x);
        receiver.kerl().append(y);

        delegate.seal(InteractionSpecification.newBuilder());
        var own = delegate.delegateRotate(RotationSpecification.newBuilder());
        delegator.rotate();
        delegator.seal(seals(own));
        for (var n : List.of(sender, receiver)) {
            copy(log, n.kerl(), delegator.getIdentifier());
        }
        var brought = events(log, delegate.getIdentifier());
        brought.removeFirst();
        brought.add(own);
        sender.kerl().append(brought, Collections.emptyList());
        gossip(sender, receiver);
        var converged = own.hash(ALGORITHM)
                           .equals(receiver.kerl().getKeyState(delegate.getIdentifier()).getDigest());
        assertTrue(converged);
    }

    /**
     * The delegator seals the owner's two rotations, and a false one beside the first. One replica has the owner's when
     * the false one comes, and the other has the false one when they come. The order of the seals decides in both.
     */
    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    public void theOrderOfTheSealsDecides(int falseOneAt) throws Exception {
        var keys = new MemKeyStore();
        var log = new MemKERL(ALGORITHM);
        var delegator = new StereotomyImpl(keys, log, entropy(1)).newIdentifier();
        var delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        var a = node();
        var b = node();
        for (var n : List.of(a, b)) {
            copy(log, n.kerl(), delegator.getIdentifier());
            copy(log, n.kerl(), delegate.getIdentifier());
        }
        var y = falseRotation(keys, log, delegator, delegate, 4);
        var first = delegate.delegateRotate(RotationSpecification.newBuilder());
        var sealing = delegator.seal(seals(first));
        delegate.commit(first, ProtobufEventFactory.INSTANCE.attachment(first, new AttachmentImpl(
        Seal.EventSeal.construct(sealing.getIdentifier(), sealing.getDigest(),
                                 sealing.getSequenceNumber().longValue()))));
        if (falseOneAt == 1) {
            delegator.seal(seals(y));
        }
        var interaction = delegate.seal(InteractionSpecification.newBuilder());
        var second = delegate.delegateRotate(RotationSpecification.newBuilder());
        delegator.seal(seals(second));
        if (falseOneAt == 2) {
            delegator.seal(seals(y));
        }
        for (var n : List.of(a, b)) {
            copy(log, n.kerl(), delegator.getIdentifier());
        }
        a.kerl().append(List.of(first, log.getKeyEvent(interaction), second), Collections.emptyList());
        b.kerl().append(y);
        for (int i = 0; i < 3; i++) {
            gossip(a, b);
            gossip(b, a);
        }
        // a rotation that was followed before the other one was sealed is not undone
        var counts = (falseOneAt == 1 ? y : second).hash(ALGORITHM);
        assertEquals(counts, a.kerl().getKeyState(delegate.getIdentifier()).getDigest());
        assertEquals(counts, b.kerl().getKeyState(delegate.getIdentifier()).getDigest());
    }

    @Test
    public void theOwnRotationReachesTheOthers() throws Exception {
        probe(false);
    }

    @Test
    public void senderKeepsASupersededRotation() throws Exception {
        probe(true);
    }

    /** Each names another delegator, which has sealed none of them */
    @Test
    public void falseDelegatesDoNotKeepOthersOut() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 9 });
        var truth = new MemKERL(ALGORITHM); // what the replicas of the delegators have
        var other = new MemKERL(ALGORITHM); // used to make claims only

        var pool = JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), "", "");
        try (var c = pool.getConnection()) {
            var database = new H2Database();
            database.setConnection(new JdbcConnection(c));
            try (var l = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(), database)) {
                l.update((String) null);
            }
        }
        SealedLogs.Logs reader = (Identifier id, Instant deadline) -> {
            var builder = KERL_.newBuilder();
            for (long s = 0; truth.getKeyState(id, ULong.valueOf(s)) != null; s++) {
                var event = truth.getKeyEvent(truth.getKeyState(id, ULong.valueOf(s)).getCoordinates());
                try {
                    builder.addEvents(KeyEventWithAttachments.parseFrom(event.toKeyEvent_().toByteString()));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return KeyLogs.read(id, builder.build(), ALGORITHM).filter(x -> !x.events().isEmpty());
        };
        var seals = new SealedLogs(reader, Executors.newVirtualThreadPerTaskExecutor());
        var direct = new UniKERLDirectPooled(pool, ALGORITHM, seals);
        KERL.AppendKERL receiver = new CachingKERL(f -> {
            try (var k = direct.create()) {
                return f.apply(k);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        var space = new KerlSpace(pool, ALGORITHM.getOrigin(), ALGORITHM,
                                  new KerlSpace.Appending() {
                                      @Override
                                      public <T> T append(List<KeyEvent> events, KERL kerl, Supplier<T> append) {
                                          return seals.with(events, kerl, Duration.ofSeconds(5), append);
                                      }

                                      @Override
                                      public Delegations delegations() {
                                          return seals;
                                      }
                                  });

        var batch = new ArrayList<KeyEventWithAttachmentAndValidations_>();
        // delegated inceptions with no seal now, each of another delegator
        for (int i = 0; i < 3 * SealedLogs.MAX_DELEGATORS; i++) {
            var d = new StereotomyImpl(new MemKeyStore(), truth, entropy).newIdentifier();
            var claim = new StereotomyImpl(new MemKeyStore(), other, entropy).newDelegatedIdentifier(
            d.getIdentifier(), IdentifierSpecification.newBuilder());
            receiver.append((KeyEvent) truth.getKeyEvent(d.getCoordinates()));
            batch.add(item(claim));
        }
        // one sound delegation
        var delegator = new StereotomyImpl(new MemKeyStore(), truth, entropy).newIdentifier();
        receiver.append((KeyEvent) truth.getKeyEvent(delegator.getCoordinates()));
        var delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        batch.add(item(truth.getKeyEvent(delegate.getCoordinates())));
        var sealing = truth.getKeyEvent(delegator.getCoordinates());
        batch.add(item(sealing));

        // others are asked each time, so it does not take long
        for (int round = 0; round < 200 && receiver.getKeyState(delegate.getIdentifier()) == null; round++) {
            space.update(batch, receiver);
        }
        assertNotNull(receiver.getKeyState(delegate.getIdentifier()));
    }

    /** What is stored between a rotation and the fork is not sent, and there can be any amount of it */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void theRotationAfterALongRunOfInteractionsIsTaken(boolean delegated) throws Exception {
        var keys = new MemKeyStore();
        var log = new MemKERL(ALGORITHM);
        var delegator = new StereotomyImpl(keys, log, entropy(1)).newIdentifier();
        var owner = delegated ? delegator.newIdentifier(IdentifierSpecification.newBuilder()) : delegator;
        for (int i = 0; i < 100; i++) {
            owner.seal(InteractionSpecification.newBuilder());
        }
        var thiefLog = new MemKERL(ALGORITHM);
        copy(log, thiefLog, delegator.getIdentifier());
        copy(log, thiefLog, owner.getIdentifier());
        var thief = new StereotomyImpl(stolen(keys, log, owner.getIdentifier()), thiefLog, entropy(5)).controlOf(
        owner.getIdentifier());
        KeyEvent falsehood;
        if (delegated) {
            falsehood = thief.delegateRotate(RotationSpecification.newBuilder());
            delegator.seal(seals(falsehood));
        } else {
            falsehood = thiefLog.getKeyEvent(thief.seal(seals(log.getKeyEvent(owner.getCoordinates()))));
        }
        var node = node();
        copy(log, node.kerl(), delegator.getIdentifier());
        copy(log, node.kerl(), owner.getIdentifier());
        node.kerl().append(falsehood);
        assertEquals(falsehood.hash(ALGORITHM), node.kerl().getKeyState(owner.getIdentifier()).getDigest());

        var interaction = log.getKeyEvent(owner.seal(InteractionSpecification.newBuilder()));
        KeyEvent own;
        if (delegated) {
            var rotation = owner.delegateRotate(RotationSpecification.newBuilder());
            var sealing = delegator.seal(seals(rotation));
            owner.commit(rotation, ProtobufEventFactory.INSTANCE.attachment(rotation, new AttachmentImpl(
            Seal.EventSeal.construct(sealing.getIdentifier(), sealing.getDigest(),
                                     sealing.getSequenceNumber().longValue()))));
            copy(log, node.kerl(), delegator.getIdentifier());
            own = rotation;
        } else {
            owner.rotate();
            own = log.getKeyEvent(log.getKeyState(owner.getIdentifier()).getCoordinates());
        }
        node.space().update(List.of(item(interaction), item(own)), node.kerl());
        assertEquals(own.hash(ALGORITHM), node.kerl().getKeyState(owner.getIdentifier()).getDigest());
    }

    /**
     * The owner had rotations sealed and went on without them. Whoever took them sends them all, each time, and those
     * from before the own rotation come first
     *
     * @param updates after how many the own rotation is there. A few rotations are tried in any case, and more begin at a
     *                random one, so that 60 are enough but for one time in 10^15
     */
    @ParameterizedTest
    @CsvSource({ "4,1", "16,60" })
    public void theRotationAfterManyAbandonedOnesIsTaken(int abandoned, int updates) throws Exception {
        var keys = new MemKeyStore();
        var log = new MemKERL(ALGORITHM);
        var node = node();
        var batch = new ArrayList<KeyEventWithAttachmentAndValidations_>();
        var own = afterAbandoned(abandoned, new StereotomyImpl(keys, log, entropy(1)).newIdentifier(), keys, log, node,
                                 batch);

        assertTrue(isTakenWithin(updates, own, node, () -> node.space().update(batch, node.kerl())));
    }

    /** The limit is reached for ten others too, each time */
    @Test
    public void whatIsLeftOfOthersDoesNotKeepARotationOut() throws Exception {
        var keys = new MemKeyStore();
        var log = new MemKERL(ALGORITHM);
        var delegator = new StereotomyImpl(keys, log, entropy(1)).newIdentifier();
        var node = node();
        var batch = new ArrayList<KeyEventWithAttachmentAndValidations_>();
        var own = afterAbandoned(10, delegator, keys, log, node, batch);
        for (int i = 0; i < 10; i++) {
            afterAbandoned(9, delegator, keys, log, node, batch);
        }

        assertTrue(isTakenWithin(44, own, node, () -> node.space().update(batch, node.kerl())));
    }

    /** Another member stands at the first of the rotations, and sends that alone, after each update with all of them */
    @Test
    public void whatOneMemberLacksDoesNotKeepARotationOut() throws Exception {
        var keys = new MemKeyStore();
        var log = new MemKERL(ALGORITHM);
        var node = node();
        var batch = new ArrayList<KeyEventWithAttachmentAndValidations_>();
        var own = afterAbandoned(16, new StereotomyImpl(keys, log, entropy(1)).newIdentifier(), keys, log, node, batch);

        assertTrue(isTakenWithin(60, own, node, () -> {
            node.space().update(batch, node.kerl());
            node.space().update(batch.subList(0, 1), node.kerl());
        }));
    }

    /** Where an update begins is random, so how many it takes is not known */
    private static boolean isTakenWithin(int updates, KeyEvent own, Node node, Runnable update) {
        for (int i = 0; i < updates; i++) {
            update.run();
            if (own.hash(ALGORITHM).equals(node.kerl().getKeyState(own.getIdentifier()).getDigest())) {
                return true;
            }
        }
        return false;
    }

    /**
     * A new delegate that had so many rotations sealed and went on without them. The node has a false interaction of it
     *
     * @param batch to which the rotations are added
     * @return the rotation that counts
     */
    private static KeyEvent afterAbandoned(int abandoned, ControlledIdentifier<SelfAddressingIdentifier> delegator,
                                           MemKeyStore keys, MemKERL log, Node node,
                                           List<KeyEventWithAttachmentAndValidations_> batch) throws Exception {
        var owner = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        for (int i = 0; i < 100; i++) {
            owner.seal(InteractionSpecification.newBuilder());
        }
        copy(log, node.kerl(), delegator.getIdentifier());
        copy(log, node.kerl(), owner.getIdentifier());
        var thiefLog = new MemKERL(ALGORITHM);
        copy(log, thiefLog, delegator.getIdentifier());
        copy(log, thiefLog, owner.getIdentifier());
        var falsehood = thiefLog.getKeyEvent(
        new StereotomyImpl(stolen(keys, log, owner.getIdentifier()), thiefLog, entropy(5)).controlOf(
        owner.getIdentifier()).seal(seals(log.getKeyEvent(owner.getCoordinates()))));
        node.kerl().append(falsehood);

        for (int i = 0; i < abandoned; i++) {
            var rotation = owner.delegateRotate(RotationSpecification.newBuilder());
            delegator.seal(seals(rotation));
            batch.add(item(rotation));
            batch.add(item(log.getKeyEvent(owner.seal(InteractionSpecification.newBuilder()))));
        }
        var own = owner.delegateRotate(RotationSpecification.newBuilder());
        delegator.seal(seals(own));
        batch.add(item(own));
        copy(log, node.kerl(), delegator.getIdentifier());
        return own;
    }

    private enum NotTaken {
        /** each goes on from the one before, and none has a seal */
        UNSEALED,
        /** each goes on from the one before, and the first is not there */
        WITHOUT_THE_FIRST,
        /** each goes on from the same interactions, and none has a seal */
        BESIDE_EACH_OTHER,
        /** one that has a seal, over and over. Another was sealed after it */
        REPEATED,
        /** each goes on from the same interactions and has a seal. Another was sealed after them */
        SEALED_BESIDE_EACH_OTHER
    }

    /** Anyone can send rotations of a delegate, so they must not cost much */
    @ParameterizedTest
    @EnumSource
    public void rotationsThatAreNotTakenDoNotCostMuch(NotTaken rotations) throws Exception {
        var few = workFor(20, rotations);
        var many = workFor(80, rotations);
        assertTrue(many < 8 * few, "for 20: " + few + " for 80: " + many);
    }

    /** @return how often a log is asked about the delegate, and how many events it is given */
    private static int workFor(int count, NotTaken rotations) throws Exception {
        var keys = new MemKeyStore();
        var log = new MemKERL(ALGORITHM);
        var delegator = new StereotomyImpl(keys, log, entropy(1)).newIdentifier();
        var delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        var node = node();
        copy(log, node.kerl(), delegator.getIdentifier());
        copy(log, node.kerl(), delegate.getIdentifier());
        var known = node.kerl().getKeyState(delegate.getIdentifier()).getDigest();
        var batch = new ArrayList<KeyEventWithAttachmentAndValidations_>();
        if (rotations == NotTaken.BESIDE_EACH_OTHER) {
            for (int i = 0; i < count; i++) {
                batch.add(item(log.getKeyEvent(delegate.seal(InteractionSpecification.newBuilder()))));
            }
            for (int i = 0; i < count; i++) {
                batch.add(item(falseRotation(keys, log, delegator, delegate, i)));
            }
            known = log.getKeyState(delegate.getIdentifier()).getDigest(); // the interactions are taken
        }
        if (rotations == NotTaken.REPEATED || rotations == NotTaken.SEALED_BESIDE_EACH_OTHER) {
            for (int i = 0; i < count; i++) {
                batch.add(item(log.getKeyEvent(delegate.seal(InteractionSpecification.newBuilder()))));
            }
            var different = rotations == NotTaken.REPEATED ? 1 : count;
            for (int i = 0; i < count; i++) {
                var rotation = falseRotation(keys, log, delegator, delegate, 100 + i % different);
                if (i < different) {
                    delegator.seal(seals(rotation));
                }
                batch.add(item(rotation));
            }
            var later = falseRotation(keys, log, delegator, delegate, 99);
            delegator.seal(seals(later));
            copy(log, node.kerl(), delegator.getIdentifier());
            copy(log, node.kerl(), delegate.getIdentifier());
            node.kerl().append(later);
            known = later.hash(ALGORITHM);
        }
        var inARow = rotations == NotTaken.UNSEALED || rotations == NotTaken.WITHOUT_THE_FIRST;
        for (int i = 0; i < count && inARow; i++) {
            var rotation = delegate.delegateRotate(RotationSpecification.newBuilder());
            var sealing = delegator.seal(seals(rotation));
            delegate.commit(rotation, ProtobufEventFactory.INSTANCE.attachment(rotation, new AttachmentImpl(
            Seal.EventSeal.construct(sealing.getIdentifier(), sealing.getDigest(),
                                     sealing.getSequenceNumber().longValue()))));
            batch.add(item(rotation));
        }
        if (rotations == NotTaken.WITHOUT_THE_FIRST) {
            copy(log, node.kerl(), delegator.getIdentifier());
            batch.removeFirst();
        }
        var work = new AtomicInteger();
        var counting = (KERL.AppendKERL) Proxy.newProxyInstance(DelegationForkTest.class.getClassLoader(),
                                                                new Class<?>[] { KERL.AppendKERL.class },
                                                                (_, method, args) -> {
                                                                    if (args != null && args[0].equals(
                                                                    delegate.getIdentifier())) {
                                                                        work.incrementAndGet();
                                                                    } else if (args != null && args[0] instanceof List<?> events) {
                                                                        work.addAndGet(events.size());
                                                                    }
                                                                    try {
                                                                        return method.invoke(node.kerl(), args);
                                                                    } catch (InvocationTargetException e) {
                                                                        throw e.getCause();
                                                                    }
                                                                });
        node.space().update(batch, counting);
        assertEquals(known, node.kerl().getKeyState(delegate.getIdentifier()).getDigest());
        return work.get();
    }

    private static KeyEventWithAttachmentAndValidations_ item(KeyEvent event) {
        return KeyEventWithAttachmentAndValidations_.newBuilder().setEvent(event.toKeyEvent_()).build();
    }
}
