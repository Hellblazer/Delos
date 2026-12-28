/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.db.UniKERLDirect;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.MissingSealException;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbc.JdbcConnection;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.SecureRandom;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An inception or rotation of a delegate counts only with the seal of its delegator. The seals can be those of a thief of
 * the delegator's current key, until the delegator rotates.
 *
 * @author hal.hildebrand
 */
public class DelegationSealTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private static SecureRandom entropy(int seed) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { (byte) seed });
        return entropy;
    }

    private static KERL.AppendKERL log(String kind) throws Exception {
        if (kind.equals("memory")) {
            return new MemKERL(ALGORITHM);
        }
        var url = "jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID());
        var database = new H2Database();
        database.setConnection(
        new liquibase.database.jvm.JdbcConnection(new JdbcConnection(url, new Properties(), "", "", false)));
        try (var liquibase = new Liquibase("/stereotomy/initialize.xml", new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
        }
        return new UniKERLDirect(new JdbcConnection(url, new Properties(), "", "", false), ALGORITHM,
                                 Delegations.SAME_LOG);
    }

    private static InteractionSpecification.Builder seals(KeyEvent... events) {
        return InteractionSpecification.newBuilder()
                                       .addAllSeals(Stream.of(events)
                                                          .map(e -> (Seal) EventSeal.construct(e.getIdentifier(),
                                                                                               e.hash(ALGORITHM),
                                                                                               e.getSequenceNumber()
                                                                                                .longValue()))
                                                          .toList());
    }

    private static AttachmentEvent commitment(KeyEvent event, EventCoordinates sealing) {
        return ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(
        EventSeal.construct(sealing.getIdentifier(), sealing.getDigest(), sealing.getSequenceNumber().longValue())));
    }

    /** A key store with the present keys of the identifier, and its next ones */
    private static MemKeyStore stolen(StereotomyKeyStore keys, KERL log, Identifier identifier) {
        var establishment = (com.hellblazer.delos.stereotomy.event.EstablishmentEvent) log.getKeyEvent(
        log.getKeyState(identifier).getLastEstablishmentEvent());
        var at = KeyCoordinates.of(establishment, 0);
        var stolen = new MemKeyStore();
        stolen.storeKey(at, keys.getKey(at).orElseThrow());
        stolen.storeNextKey(at, keys.getNextKey(at).orElseThrow());
        keys.getInteractions(identifier).forEach(stolen::storeInteraction); // else it would not follow them
        return stolen;
    }

    private static List<KeyEvent> events(KERL log, Identifier identifier) {
        var events = new java.util.ArrayList<KeyEvent>();
        for (long s = 0; log.getKeyState(identifier, ULong.valueOf(s)) != null; s++) {
            events.add(log.getKeyEvent(log.getKeyState(identifier, ULong.valueOf(s)).getCoordinates()));
        }
        return events;
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void anOutsiderIsNoDelegate(String kind) throws Exception {
        var log = log(kind);
        var delegator = new StereotomyImpl(new MemKeyStore(), log, entropy(1)).newIdentifier();
        var outsider = new StereotomyImpl(new MemKeyStore(), log, entropy(2));

        var claim = outsider.newDelegatedIdentifier(delegator.getIdentifier(), IdentifierSpecification.newBuilder());
        assertThrows(MissingSealException.class, () -> log.append(claim));
        assertThrows(MissingSealException.class, () -> outsider.newIdentifier(delegator.getIdentifier(),
                                                                              IdentifierSpecification.newBuilder()));
        assertNull(log.getKeyState(claim.getIdentifier()));

        // it was no refusal
        delegator.seal(seals(claim));
        assertNotNull(log.append(claim));
    }

    /** Without a delegator there is nobody to ask for a seal */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void onlyADelegateHasDelegatedRotations(String kind) throws Exception {
        var log = log(kind);
        var identifier = new StereotomyImpl(new MemKeyStore(), log, entropy(1)).newIdentifier();
        var rotation = identifier.delegateRotate(RotationSpecification.newBuilder());
        assertThrows(InvalidKeyEventException.class, () -> log.append(rotation));
        assertThrows(InvalidKeyEventException.class, () -> log.append(List.of(rotation), List.of()));
    }

    /** What the seal is for: this event, and not another of the same delegate */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aRotationNeedsItsOwnSeal(String kind) throws Exception {
        var log = log(kind);
        var delegator = new StereotomyImpl(new MemKeyStore(), log, entropy(1)).newIdentifier();
        var delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
        assertEquals(delegator.getIdentifier(), delegate.getDelegatingIdentifier().orElseThrow());
        assertThrows(UnsupportedOperationException.class, delegate::rotate);

        var rotation = delegate.delegateRotate(RotationSpecification.newBuilder());
        assertThrows(MissingSealException.class, () -> log.append(rotation));
        var sealing = delegator.seal(seals(rotation));
        delegate.commit(rotation, commitment(rotation, sealing));
        assertEquals(rotation.getCoordinates(), log.getKeyState(delegate.getIdentifier()).getCoordinates());
        delegate.seal(InteractionSpecification.newBuilder());
        assertEquals(3, events(log, delegate.getIdentifier()).size());
    }

    /** The owner has done something before its rotation, which comes with it */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void theRotationSealedLaterCounts(String kind) throws Exception {
        for (var interactions : new int[] { 0, 2 }) {
            var theft = new Theft(kind);
            var stolen = theft.thief.delegateRotate(RotationSpecification.newBuilder());
            theft.delegator.seal(seals(stolen)); // it was deceived
            theft.copyDelegator();
            theft.other.append(stolen);

            for (int i = 0; i < interactions; i++) {
                theft.delegate.seal(InteractionSpecification.newBuilder());
            }
            var own = theft.delegate.delegateRotate(RotationSpecification.newBuilder());
            var brought = events(theft.log, theft.delegate.getIdentifier());
            brought.removeFirst();
            brought.add(own);
            assertThrows(MissingSealException.class, () -> theft.other.append(brought, Collections.emptyList()));

            theft.delegator.seal(seals(own));
            theft.copyDelegator();
            theft.other.append(brought, Collections.emptyList());
            assertEquals(own.hash(ALGORITHM),
                         theft.other.getKeyState(theft.delegate.getIdentifier()).getDigest(), kind);
            assertEquals(2 + interactions, events(theft.other, theft.delegate.getIdentifier()).size());
            assertThrows(InvalidKeyEventException.class, () -> theft.other.append(stolen), "it was sealed earlier");
        }
    }

    /** Anyone can send such rotations, and the interactions before one can be many. So its seal is looked for first */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void theSealIsLookedForBeforeTheInteractionsAreVerified(String kind) throws Exception {
        var theft = new Theft(kind);
        theft.thief.seal(seals(theft.log.getKeyEvent(theft.delegator.getCoordinates())));
        var first = theft.delegate.seal(InteractionSpecification.newBuilder());
        theft.delegate.seal(InteractionSpecification.newBuilder());
        var own = theft.delegate.delegateRotate(RotationSpecification.newBuilder());
        // the second interaction is left out, which only the verification shows
        var gap = List.of(theft.log.getKeyEvent(first), own);
        assertThrows(MissingSealException.class, () -> theft.other.append(gap, List.of()));
        theft.seal(own);
        theft.copyDelegator();
        assertThrows(InvalidKeyEventException.class, () -> theft.other.append(gap, List.of()));
    }

    /** A rotation that was followed before the other one was sealed is not undone */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aSealedRotationThatWasFollowedStays(String kind) throws Exception {
        var theft = new Theft(kind);
        var first = theft.thief.delegateRotate(RotationSpecification.newBuilder());
        theft.seal(first);
        theft.copyDelegator();
        theft.thief.commit(first, commitment(first, theft.delegator.getCoordinates()));
        var second = theft.thief.delegateRotate(RotationSpecification.newBuilder());
        theft.seal(second);
        theft.copyDelegator();
        theft.thief.commit(second, commitment(second, theft.delegator.getCoordinates()));

        var own = theft.delegate.delegateRotate(RotationSpecification.newBuilder());
        theft.seal(own);
        theft.copyDelegator();
        assertThrows(InvalidKeyEventException.class, () -> theft.other.append(own));
        assertEquals(second.hash(ALGORITHM), theft.other.getKeyState(theft.delegate.getIdentifier()).getDigest());
    }

    /**
     * Someone has the current key of the delegator and seals false rotations, one after the other. The rotation of the
     * delegator takes the seals out of its log, and all of those rotations give way.
     */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void falseRotationsGiveWayWhenTheirSealsAreGone(String kind) throws Exception {
        for (var rotations : new int[] { 1, 2, 3 }) {
            var theft = new Theft(kind);
            var forger = new StereotomyImpl(stolen(theft.keys, theft.log, theft.delegator.getIdentifier()), theft.other,
                                            entropy(4)).controlOf(theft.delegator.getIdentifier());
            DelegatedRotationEvent last = null;
            for (int i = 0; i < rotations; i++) {
                last = theft.thief.delegateRotate(RotationSpecification.newBuilder());
                theft.thief.commit(last, commitment(last, forger.seal(seals(last))));
            }
            assertEquals(last.hash(ALGORITHM), theft.other.getKeyState(theft.delegate.getIdentifier()).getDigest());

            var own = theft.delegate.delegateRotate(RotationSpecification.newBuilder());
            theft.seal(own);
            theft.delegator.rotate();
            theft.copyDelegator();
            theft.other.append(own);
            assertEquals(own.hash(ALGORITHM), theft.other.getKeyState(theft.delegate.getIdentifier()).getDigest(),
                         "after: " + rotations);
            assertEquals(2, events(theft.other, theft.delegate.getIdentifier()).size());
        }
    }

    /** The owner's rotation was there first, and a false one has taken its place */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void theOwnRotationComesBack(String kind) throws Exception {
        for (var interactions : new int[] { 0, 2 }) {
            var theft = new Theft(kind);
            var stolen = theft.thief.delegateRotate(RotationSpecification.newBuilder());
            for (int i = 0; i < interactions; i++) {
                theft.delegate.seal(InteractionSpecification.newBuilder());
            }
            var own = theft.delegate.delegateRotate(RotationSpecification.newBuilder());
            var brought = events(theft.log, theft.delegate.getIdentifier());
            brought.removeFirst();
            brought.add(own);
            theft.seal(own);
            theft.copyDelegator();
            theft.other.append(brought, Collections.emptyList());

            var forger = new StereotomyImpl(stolen(theft.keys, theft.log, theft.delegator.getIdentifier()), theft.other,
                                            entropy(4)).controlOf(theft.delegator.getIdentifier());
            forger.seal(seals(stolen));
            theft.other.append(stolen);
            assertEquals(stolen.hash(ALGORITHM), theft.other.getKeyState(theft.delegate.getIdentifier()).getDigest());

            theft.delegator.rotate();
            theft.copyDelegator();
            theft.other.append(brought, Collections.emptyList());
            assertEquals(brought.stream().map(e -> e.hash(ALGORITHM)).toList(),
                         events(theft.other, theft.delegate.getIdentifier()).stream()
                                                                          .skip(1)
                                                                          .map(e -> e.hash(ALGORITHM))
                                                                          .toList());
        }
    }

    /** It can have the same number as that of the thief, or a lower one, and the interactions before it come first */
    @ParameterizedTest
    @CsvSource({ "2, 2, 100", "2, 2, 2", "1, 2, 100", "1, 2, 1", "3, 5, 2" })
    public void theOwnRotationIsLearnedInParts(int own, int others, int limit) throws Exception {
        var theft = new Theft("memory");
        for (int i = 0; i < others; i++) {
            theft.thief.seal(seals(theft.log.getKeyEvent(theft.delegator.getCoordinates())));
        }
        var stolen = theft.thief.delegateRotate(RotationSpecification.newBuilder());
        theft.seal(stolen);
        theft.copyDelegator();
        theft.other.append(stolen);
        for (int i = 0; i < own; i++) {
            theft.delegate.seal(InteractionSpecification.newBuilder());
        }
        var rotation = theft.delegate.delegateRotate(RotationSpecification.newBuilder());
        theft.seal(rotation);
        theft.log.append(rotation);
        theft.copyDelegator();
        var id = theft.delegate.getIdentifier();
        var source = new KnownKeys(theft.log);
        assertTrue(new KnownKeys(theft.other).learn(id, after -> source.eventsAfter(id, after, limit)));
        assertEquals(rotation.hash(ALGORITHM), theft.other.getKeyState(id).getDigest());
    }

    /** The log has had it before, and keeps it beside the false one that took its place */
    @ParameterizedTest
    @CsvSource({ "memory, 0, 1", "memory, 2, 1", "memory, 2, 2", "memory, 2, 3", "memory, 2, 100", "memory, 99, 100",
                 "database, 2, 2", "database, 2, 100", "database, 99, 100" })
    public void theOwnRotationComesBackInParts(String kind, int interactions, int limit) throws Exception {
        var theft = new Theft(kind);
        var stolen = theft.thief.delegateRotate(RotationSpecification.newBuilder());
        for (int i = 0; i < interactions; i++) {
            theft.delegate.seal(InteractionSpecification.newBuilder());
        }
        var own = theft.delegate.delegateRotate(RotationSpecification.newBuilder());
        theft.seal(own);
        theft.log.append(own);
        theft.copyDelegator();
        var id = theft.delegate.getIdentifier();
        theft.other.append(events(theft.log, id).stream().skip(1).toList(), Collections.emptyList());

        var forger = new StereotomyImpl(stolen(theft.keys, theft.log, theft.delegator.getIdentifier()), theft.other,
                                        entropy(4)).controlOf(theft.delegator.getIdentifier());
        forger.seal(seals(stolen));
        theft.other.append(stolen);
        assertEquals(stolen.hash(ALGORITHM), theft.other.getKeyState(id).getDigest());

        theft.delegator.rotate();
        theft.copyDelegator();
        var source = new KnownKeys(theft.log);
        assertTrue(new KnownKeys(theft.other).learn(id, after -> source.eventsAfter(id, after, limit)));
        assertEquals(own.hash(ALGORITHM), theft.other.getKeyState(id).getDigest());
    }

    /** The first replica has only what the owners did. The second one has the events up to the delegate's inception */
    private static class Theft {
        private final MemKeyStore                                    keys = new MemKeyStore();
        private final KERL.AppendKERL                                log;
        private final KERL.AppendKERL                                other;
        private final ControlledIdentifier<SelfAddressingIdentifier> delegator;
        private final ControlledIdentifier<SelfAddressingIdentifier> delegate;
        private final ControlledIdentifier<SelfAddressingIdentifier> thief; // has the next key of the delegate

        private Theft(String kind) throws Exception {
            log = log(kind);
            other = log(kind);
            delegator = new StereotomyImpl(keys, log, entropy(1)).newIdentifier();
            delegate = delegator.newIdentifier(IdentifierSpecification.newBuilder());
            copyDelegator();
            other.append(log.getKeyEvent(delegate.getCoordinates()));
            thief = new StereotomyImpl(stolen(keys, log, delegate.getIdentifier()), other, entropy(3)).controlOf(
            delegate.getIdentifier());
        }

        private void copyDelegator() {
            var events = events(log, delegator.getIdentifier());
            var has = 0;
            while (has < events.size() && events.get(has)
                                                .hash(ALGORITHM)
                                                .equals(digest(other.getKeyState(delegator.getIdentifier(),
                                                                                 ULong.valueOf(has))))) {
                has++;
            }
            if (has < events.size()) {
                other.append(events.subList(has, events.size()), Collections.emptyList());
            }
        }

        private com.hellblazer.delos.cryptography.Digest digest(KeyState state) {
            return state == null ? null : state.getDigest();
        }

        private void seal(KeyEvent event) {
            delegator.seal(seals(event));
        }
    }
}
