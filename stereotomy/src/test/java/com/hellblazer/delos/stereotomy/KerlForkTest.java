/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirect;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.Seal.EventSeal;
import com.hellblazer.delos.stereotomy.event.proto.EventCommon;
import com.hellblazer.delos.stereotomy.event.protobuf.InteractionEventImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.jks.FileKeyStore;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.MissingEventException;
import com.hellblazer.delos.stereotomy.processing.UnmetSigningThresholdException;
import com.hellblazer.delos.stereotomy.processing.UnmetWitnessThresholdException;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbc.JdbcConnection;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.KeyPair;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An event extends an identifier only from its current state. An event chained to an earlier state is a fork, even when
 * the keys of that earlier state signed it. Only a rotation may go back, and only over interactions.
 *
 * @author hal.hildebrand
 */
public class KerlForkTest {
    @TempDir
    private java.io.File keys;
    private SecureRandom entropy;

    private static KERL.AppendKERL kerl(String kind) throws Exception {
        return kind.equals("memory") ? new MemKERL(DigestAlgorithm.DEFAULT) : new UniKERLDirect(connect(database()),
                                                                                                DigestAlgorithm.DEFAULT);
    }

    private static JdbcConnection connect(String url) throws Exception {
        return new JdbcConnection(url, new Properties(), "", "", false);
    }

    private static String database() throws Exception {
        var url = "jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID());
        var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(connect(url)));
        try (var liquibase = new Liquibase("/stereotomy/initialize.xml", new ClassLoaderResourceAccessor(),
                                           database)) {
            liquibase.update((String) null);
        }
        return url;
    }

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void retiredKeyCannotExtendTheLog(String kind) throws Exception {
        var scenario = new Scenario(kind);
        var rotated = scenario.kerl.getKeyState(scenario.inception.getIdentifier());

        assertThrows(InvalidKeyEventException.class, () -> scenario.kerl.append(scenario.oldInteraction));
        assertThrows(InvalidKeyEventException.class,
                     () -> scenario.kerl.append(List.of(scenario.oldInteraction), Collections.emptyList()));
        assertThrows(InvalidKeyEventException.class, () -> scenario.kerl.append(scenario.oldRotation),
                     "a second rotation from the inception state");

        assertEquals(rotated, scenario.kerl.getKeyState(scenario.inception.getIdentifier()));
        assertNotEquals(scenario.oldInteraction, scenario.kerl.getKeyEvent(scenario.oldInteraction.getCoordinates()));
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void replayLeavesTheCurrentStateAlone(String kind) throws Exception {
        var scenario = new Scenario(kind);
        var rotated = scenario.kerl.getKeyState(scenario.inception.getIdentifier());

        var replayed = scenario.kerl.append(scenario.inception);

        assertEquals(scenario.inception.getCoordinates(), replayed.getCoordinates());
        assertEquals(rotated, scenario.kerl.getKeyState(scenario.inception.getIdentifier()));
        scenario.owner.seal(InteractionSpecification.newBuilder());
        assertEquals(2, scenario.kerl.getKeyState(scenario.inception.getIdentifier()).getSequenceNumber().intValue());
    }

    /**
     * A replica that missed the rotation still believes the retired key, and accepts interactions signed with it. The
     * rotation has to win when it arrives.
     */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void rotationSupersedesInteractions(String kind) throws Exception {
        var scenario = new Scenario(kind);
        var identifier = scenario.inception.getIdentifier();
        var rotation = scenario.kerl.getKeyEvent(scenario.owner.getCoordinates());
        scenario.owner.seal(InteractionSpecification.newBuilder());
        var next = scenario.kerl.getKeyEvent(scenario.owner.getCoordinates());

        var lagging = kerl(kind);
        lagging.append(scenario.inception);
        lagging.append(scenario.oldInteraction);
        lagging.append(scenario.laterOldInteraction);
        assertEquals(2, lagging.getKeyState(identifier).getSequenceNumber().intValue());

        lagging.append(rotation);
        assertEquals(rotation.getCoordinates(), lagging.getKeyState(identifier).getCoordinates());
        assertEquals(rotation.getCoordinates(), lagging.getKeyState(identifier, ULong.valueOf(1)).getCoordinates());
        assertNull(lagging.getKeyState(identifier, ULong.valueOf(2)), "superseded");
        assertThrows(InvalidKeyEventException.class, () -> lagging.append(scenario.oldRotation));

        lagging.append(next);
        assertEquals(scenario.kerl.getKeyState(identifier), lagging.getKeyState(identifier));
        assertEquals(next.getCoordinates(), lagging.getKeyState(identifier, ULong.valueOf(2)).getCoordinates());
        assertEquals(3, lagging.kerl(identifier).size());
    }

    /** The cache answers as the log does, also about the events that a rotation has taken the place of */
    @ParameterizedTest
    @CsvSource({ "memory,true", "database,true", "memory,false", "database,false" })
    public void theCacheFollowsARotation(String kind, boolean single) throws Exception {
        var scenario = new Scenario("memory");
        var rotation = scenario.kerl.getKeyEvent(scenario.owner.getCoordinates());
        var removed = List.of(scenario.oldInteraction, scenario.laterOldInteraction);

        var store = kerl(kind);
        var cached = new CachingKERL(f -> f.apply(store));
        cached.append(scenario.inception);
        for (var event : removed) {
            cached.append(event);
            assertEquals(event, cached.getKeyEvent(event.getCoordinates()));
            assertNotNull(cached.getKeyState(event.getCoordinates()));
        }

        if (single) {
            cached.append(rotation);
        } else {
            cached.append(List.of(rotation), List.of());
        }
        for (var event : removed) {
            var coordinates = event.getCoordinates();
            assertEquals(store.getKeyEvent(coordinates), cached.getKeyEvent(coordinates));
            assertEquals(store.getKeyState(coordinates), cached.getKeyState(coordinates));
        }
    }

    /**
     * Whoever passes an event on can change what its signature does not cover. The owner's chain goes on whichever copy
     * a log was given, and a copy without the owner's signature is refused.
     */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aChangedCopyDoesNotReplaceTheEvent(String kind) throws Exception {
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(new MemKeyStore(), source, entropy).newIdentifier();
        owner.seal(InteractionSpecification.newBuilder());
        owner.rotate();
        owner.seal(InteractionSpecification.newBuilder());
        var events = source.kerl(owner.getIdentifier()).stream().map(e -> e.event()).sorted(
        java.util.Comparator.comparing(KeyEvent::getSequenceNumber)).toList();
        assertEquals(4, events.size());

        var kerl = kerl(kind);
        for (var event : events) {
            var unsigned = changed(event, c -> c.clearAuthentication());
            assertThrows(InvalidKeyEventException.class, () -> kerl.append(unsigned), event.toString());
            var mangled = changed(event, c -> c.setAuthentication(c.getAuthenticationBuilder()
                                                                   .setSignatures(0, ByteString.copyFrom(new byte[64]))));
            assertThrows(InvalidKeyEventException.class, () -> kerl.append(mangled), event.toString());
            var padded = changed(event, c -> c.setAuthentication(c.getAuthenticationBuilder()
                                                                  .addSignatures(ByteString.copyFrom(new byte[64]))));
            assertThrows(InvalidKeyEventException.class, () -> kerl.append(padded), event.toString());

            var copy = changed(event, c -> c.setUnknownFields(
            UnknownFieldSet.newBuilder()
                           .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
                           .build()));
            assertFalse(java.util.Arrays.equals(event.getBytes(), copy.getBytes()));
            assertEquals(event.hash(DigestAlgorithm.DEFAULT), copy.hash(DigestAlgorithm.DEFAULT));
            kerl.append(copy);
            // the owner's own copy is the same event
            assertEquals(event.getCoordinates(), kerl.append(event).getCoordinates());
        }
        assertEquals(source.getKeyState(owner.getIdentifier()), kerl.getKeyState(owner.getIdentifier()));
    }

    /** The signature of a first event does not cover the event it claims to follow */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void theFirstEventFollowsNoOther(String kind) throws Exception {
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), source, entropy);
        var other = source.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
        var owner = stereotomy.newIdentifier();
        var inception = source.getKeyEvent(owner.getCoordinates());

        var kerl = kerl(kind);
        kerl.append(other);
        for (var previous : List.of(other.getCoordinates(), inception.getCoordinates())) {
            var copy = changed(inception, c -> c.setPrevious(previous.toEventCoords()));
            assertThrows(InvalidKeyEventException.class, () -> kerl.append(copy));
        }
        kerl.append(inception);
        assertEquals(1, kerl.kerl(owner.getIdentifier()).size());
        assertEquals(source.getKeyState(owner.getIdentifier()), kerl.getKeyState(owner.getIdentifier()));
    }

    /** A member signs all the time. There is a key for it while a rotation forgets the one before */
    @Test
    public void thereIsASignerWhileTheKeysAreReplaced() throws Exception {
        var asked = new CompletableFuture<Signer>();
        var id = new AtomicReference<ControlledIdentifier<SelfAddressingIdentifier>>();
        var keys = new MemKeyStore() {
            @Override
            public void removeKey(KeyCoordinates coordinates) {
                super.removeKey(coordinates);
                var asking = Thread.ofPlatform().daemon().start(() -> asked.complete(id.get().getSigner()));
                while (asking.isAlive() && asking.getState() != Thread.State.WAITING) {
                    Thread.onSpinWait();
                }
            }
        };
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        id.set(new StereotomyImpl(keys, new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
        id.get().rotate();
        var signer = asked.get(10, TimeUnit.SECONDS);
        assertNotNull(signer);
        assertTrue(id.get().getVerifier().orElseThrow().verify(signer.sign("this"), "this"));
    }

    /**
     * The inception statement names the delegator, and the identifier is derived from the statement. The event has
     * another field for the delegator that nothing covers.
     */
    @Test
    public void theDelegatorCannotBeChanged() {
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var delegator = stereotomy.newIdentifier();
        var other = stereotomy.newIdentifier();
        var delegated = kerl.getKeyEvent(delegator.newIdentifier(IdentifierSpecification.newBuilder()).getCoordinates());
        var changed = delegated.toKeyEvent_().getInception().toBuilder().setDelegatingPrefix(
        other.getIdentifier().toIdent()).build();

        var elsewhere = new MemKERL(DigestAlgorithm.DEFAULT);
        kerl.kerl(delegator.getIdentifier()).forEach(e -> elsewhere.append(e.event()));
        var state = elsewhere.append(ProtobufEventFactory.toKeyEvent(changed));
        assertEquals(delegator.getIdentifier(), state.getDelegatingIdentifier().orElseThrow());
    }

    private static KeyEvent changed(KeyEvent event, UnaryOperator<EventCommon.Builder> change) {
        var e = event.toKeyEvent_();
        return switch (e.getEventCase()) {
            case INCEPTION -> ProtobufEventFactory.toKeyEvent(
            e.getInception().toBuilder().setCommon(change.apply(e.getInception().getCommon().toBuilder())).build());
            case ROTATION -> ProtobufEventFactory.toKeyEvent(
            e.getRotation().toBuilder().setCommon(change.apply(e.getRotation().getCommon().toBuilder())).build());
            case INTERACTION -> new InteractionEventImpl(
            e.getInteraction().toBuilder().setCommon(change.apply(e.getInteraction().getCommon().toBuilder())).build());
            default -> throw new IllegalArgumentException(e.toString());
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void eventMustChainToItsOwnIdentifier(String kind) throws Exception {
        var kerl = kerl(kind);
        var keyStore = new MemKeyStore();
        var attacker = new StereotomyImpl(keyStore, kerl, entropy).newIdentifier();
        var elsewhere = new MemKERL(DigestAlgorithm.DEFAULT);
        var victim = new StereotomyImpl(new MemKeyStore(), elsewhere, entropy).newIdentifier();
        var key = keyStore.getKey(KeyCoordinates.of(attacker.getLastEstablishingEvent(), 0)).orElseThrow();
        var forged = interaction(victim.getIdentifier(), attacker.getCoordinates(), attacker.getDigest(), key);

        assertThrows(InvalidKeyEventException.class, () -> kerl.append(forged));
        assertNull(kerl.getKeyState(victim.getIdentifier()));
        kerl.append(elsewhere.getKeyEvent(victim.getCoordinates()));
        assertEquals(victim.getCoordinates(), kerl.getKeyState(victim.getIdentifier()).getCoordinates());
    }

    /**
     * The holder of the current key can sign an interaction that names the wrong prior event. Were it accepted, no
     * rotation could be built on it.
     */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void interactionMustNameThePriorEvent(String kind) throws Exception {
        var kerl = kerl(kind);
        var keyStore = new MemKeyStore();
        var owner = new StereotomyImpl(keyStore, kerl, entropy).newIdentifier();
        var key = keyStore.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        var inception = owner.getCoordinates();

        assertThrows(InvalidKeyEventException.class, () -> kerl.append(
        interaction(owner.getIdentifier(), inception, DigestAlgorithm.DEFAULT.digest("wrong"), key)));
        owner.rotate();
        assertEquals(1, kerl.getKeyState(owner.getIdentifier()).getSequenceNumber().intValue());
        assertEquals("rot", kerl.getKeyState(owner.getIdentifier()).getCoordinates().getIlk());
    }

    /**
     * A refused fork shares coordinates with the event it lost to, and what follows the fork is refused as well
     */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void successorsOfAForkAreRefused(String kind) throws Exception {
        var keyStore = new MemKeyStore();
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(keyStore, source, entropy).newIdentifier();
        var identifier = owner.getIdentifier();
        var key = keyStore.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        var inception = source.getKeyEvent(owner.getCoordinates());
        owner.seal(InteractionSpecification.newBuilder());
        var first = source.getKeyEvent(owner.getCoordinates());
        owner.seal(InteractionSpecification.newBuilder());
        var second = source.getKeyEvent(owner.getCoordinates());
        owner.rotate();
        var rotation = source.getKeyEvent(owner.getCoordinates());

        var fork = interaction(identifier, inception.getCoordinates(), inception.hash(DigestAlgorithm.DEFAULT), key,
                               EventSeal.construct(identifier, DigestAlgorithm.DEFAULT.digest("fork"), 0));
        var successor = interaction(identifier, fork.getCoordinates(), fork.hash(DigestAlgorithm.DEFAULT), key);
        assertEquals(first.getCoordinates(), fork.getCoordinates());

        var kerl = kerl(kind);
        kerl.append(inception);
        kerl.append(first);
        assertThrows(InvalidKeyEventException.class, () -> kerl.append(fork));
        assertThrows(InvalidKeyEventException.class, () -> kerl.append(successor));
        kerl.append(second);
        kerl.append(rotation);
        assertEquals(source.getKeyState(identifier), kerl.getKeyState(identifier));
    }

    /**
     * The rotation chains to an interaction that the log does not have: it holds another one with the same coordinates.
     * Alone it would leave that one in the log.
     */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aRotationDoesNotFollowAConflictingInteraction(String kind) throws Exception {
        var keyStore = new MemKeyStore();
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(keyStore, source, entropy).newIdentifier();
        var identifier = owner.getIdentifier();
        var key = keyStore.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        var inception = source.getKeyEvent(owner.getCoordinates());
        var fork = interaction(identifier, inception.getCoordinates(), inception.hash(DigestAlgorithm.DEFAULT), key,
                               EventSeal.construct(identifier, DigestAlgorithm.DEFAULT.digest("fork"), 0));
        owner.seal(InteractionSpecification.newBuilder());
        var own = source.getKeyEvent(owner.getCoordinates());
        owner.rotate();
        var rotation = source.getKeyEvent(owner.getCoordinates());
        owner.seal(InteractionSpecification.newBuilder());
        var next = source.getKeyEvent(owner.getCoordinates());

        var kerl = kerl(kind);
        kerl.append(inception);
        kerl.append(fork);
        assertThrows(InvalidKeyEventException.class, () -> kerl.append(rotation));
        assertEquals(fork.getCoordinates(), kerl.getKeyState(identifier).getCoordinates());
        kerl.append(own, rotation, next);
        assertEquals(source.kerl(identifier).stream().map(e -> e.event().toKeyEvent_()).toList(),
                     kerl.kerl(identifier).stream().map(e -> e.event().toKeyEvent_()).toList());
        assertEquals(source.getKeyState(identifier), kerl.getKeyState(identifier));
    }

    /** The log has false interactions where the owner made others, and gets the rotation together with those */
    @ParameterizedTest
    @CsvSource({ "memory,0", "database,0", "memory,1", "database,1", "cached,0", "cached,1" })
    public void aRotationBringsItsInteractions(String kind, int shared) throws Exception {
        var keyStore = new MemKeyStore();
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(keyStore, source, entropy).newIdentifier();
        var identifier = owner.getIdentifier();
        var key = keyStore.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        for (int i = 0; i < 3; i++) {
            owner.seal(InteractionSpecification.newBuilder());
        }
        owner.rotate();
        owner.seal(InteractionSpecification.newBuilder());
        var own = source.kerl(identifier).stream().map(e -> e.event()).toList();
        assertEquals(6, own.size());

        var store = kerl(kind.equals("cached") ? "database" : kind);
        var kerl = kind.equals("cached") ? new CachingKERL(f -> f.apply(store)) : store;
        own.subList(0, shared + 1).forEach(kerl::append);
        var previous = own.get(shared);
        for (int i = 0; i < 4; i++) {
            var fork = interaction(identifier, previous.getCoordinates(), previous.hash(DigestAlgorithm.DEFAULT), key,
                                   EventSeal.construct(identifier, DigestAlgorithm.DEFAULT.digest("fork"), 0));
            kerl.append(fork);
            previous = fork;
        }
        var false1 = own.get(shared + 1).getCoordinates();
        kerl.appendValidations(false1, java.util.Map.of(owner.getCoordinates(),
                                                        new SignerImpl(key.getPrivate(), ULong.MIN).sign("x")));
        var before = kerl.getKeyState(identifier);
        assertNotNull(kerl.getKeyState(false1));

        // without the rotation, with one missing, or with a rotation of another key they are refused as before
        assertThrows(InvalidKeyEventException.class, () -> kerl.append(own.subList(1, 4), List.of()));
        assertThrows(InvalidKeyEventException.class,
                     () -> kerl.append(List.of(own.get(1), own.get(3), own.get(4)), List.of()));
        var forged = changed(own.get(4), c -> c.setAuthentication(c.getAuthenticationBuilder()
                                                                   .setSignatures(0, ByteString.copyFrom(new byte[64]))));
        assertThrows(InvalidKeyEventException.class,
                     () -> kerl.append(List.of(own.get(1), own.get(2), own.get(3), forged), List.of()));
        assertEquals(before, kerl.getKeyState(identifier));

        // the signature does not cover what an event claims to follow, and the log is read by following that
        var other = new StereotomyImpl(keyStore, source, entropy).newIdentifier();
        kerl.append(source.getKeyEvent(other.getCoordinates()));
        for (int i = shared + 2; i < 5; i++) {
            for (var claimed : List.of(own.get(i).getCoordinates(), own.getFirst().getCoordinates(), EventCoordinates.NONE,
                                       other.getCoordinates())) {
                var events = new java.util.ArrayList<>(own.subList(0, 5));
                events.set(i, changed(own.get(i), c -> c.setPrevious(claimed.toEventCoords())));
                assertThrows(InvalidKeyEventException.class, () -> kerl.append(events, List.of()),
                             "%s claims to follow: %s".formatted(i, claimed));
                assertEquals(before, kerl.getKeyState(identifier));
            }
        }

        assertEquals(6, kerl.append(own, List.of()).size());

        assertEquals(source.getKeyState(identifier), kerl.getKeyState(identifier));
        assertEquals(own.stream().map(e -> e.hash(DigestAlgorithm.DEFAULT)).toList(),
                     kerl.kerl(identifier).stream().map(e -> e.event().hash(DigestAlgorithm.DEFAULT)).toList());
        for (var event : own) {
            assertEquals(source.getKeyState(event.getCoordinates()), kerl.getKeyState(event.getCoordinates()));
            assertEquals(source.getKeyState(identifier, event.getSequenceNumber()),
                         kerl.getKeyState(identifier, event.getSequenceNumber()));
        }
        assertEquals(0, kerl.getValidations(false1).size(), "those of the other event");
        // and nothing brings the others back
        var last = previous;
        try {
            kerl.append(interaction(identifier, last.getCoordinates(), last.hash(DigestAlgorithm.DEFAULT), key));
        } catch (InvalidKeyEventException | MissingEventException e) {
            // a database does not keep its predecessor
        }
        assertEquals(source.getKeyState(identifier), kerl.getKeyState(identifier));
    }

    /** What a member sends again and again is looked at once */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void repeatedInteractionsAreAppendedInLittleTime(String kind) throws Exception {
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(new MemKeyStore(), source, entropy).newIdentifier();
        owner.seal(InteractionSpecification.newBuilder());
        var own = source.kerl(owner.getIdentifier()).stream().map(e -> e.event()).toList();
        var kerl = kerl(kind);
        kerl.append(own.getFirst());
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(60),
                                  () -> kerl.append(java.util.Collections.nCopies(8_000, own.getLast()), List.of()));
        assertEquals(2, kerl.kerl(owner.getIdentifier()).size());
    }

    /** Whoever has the key can make as many false interactions as they like */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void manyFalseInteractionsDoNotKeepTheRotationOut(String kind) throws Exception {
        var keyStore = new MemKeyStore();
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(keyStore, source, entropy).newIdentifier();
        var key = keyStore.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        owner.seal(InteractionSpecification.newBuilder());
        owner.rotate();
        var own = source.kerl(owner.getIdentifier()).stream().map(e -> e.event()).toList();

        var kerl = kerl(kind);
        kerl.append(own.getFirst());
        var previous = own.getFirst();
        for (int i = 0; i < 4_000; i++) {
            previous = interaction(owner.getIdentifier(), previous.getCoordinates(),
                                   previous.hash(DigestAlgorithm.DEFAULT), key,
                                   EventSeal.construct(owner.getIdentifier(), DigestAlgorithm.DEFAULT.digest("fork"), i));
            kerl.append(previous);
        }
        kerl.append(own, List.of());
        assertEquals(source.getKeyState(owner.getIdentifier()), kerl.getKeyState(owner.getIdentifier()));
    }

    /** Each event of a log is read in a loop, not in a call within the last one */
    @Test
    public void aLongLogIsRead() {
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
        for (int i = 0; i < 12_000; i++) {
            owner.seal(InteractionSpecification.newBuilder());
        }
        assertEquals(12_001, kerl.kerl(owner.getIdentifier()).size());
    }

    /**
     * An append can fail for its caller and still have reached a replica
     */
    @Test
    public void aRepeatedRotationIsTheSameEvent() {
        var fail = new AtomicBoolean();
        var replica = new MemKERL(DigestAlgorithm.DEFAULT);
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                replica.append(event);
                if (fail.get()) {
                    throw new IllegalStateException("too few replicas");
                }
                return super.append(event);
            }
        };
        var owner = new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
        fail.set(true);
        assertThrows(IllegalStateException.class, owner::rotate);
        fail.set(false);
        owner.rotate();
        owner.rotate();
        owner.seal(InteractionSpecification.newBuilder());

        assertEquals(3, kerl.getKeyState(owner.getIdentifier()).getSequenceNumber().intValue());
        assertEquals(kerl.getKeyState(owner.getIdentifier()), replica.getKeyState(owner.getIdentifier()));
    }

    /** An event signed after a rotation that only some replicas took must follow the rotation */
    @Test
    public void anUnconfirmedRotationComesBeforeTheNextEvent() {
        var fail = new AtomicBoolean();
        var replica = new MemKERL(DigestAlgorithm.DEFAULT);
        var keyStore = new MemKeyStore();
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                replica.append(event);
                if (fail.get()) {
                    throw new IllegalStateException("too few replicas");
                }
                return super.append(event);
            }
        };
        var owner = new StereotomyImpl(keyStore, kerl, entropy).newIdentifier();
        var first = KeyCoordinates.of(owner.getLastEstablishingEvent(), 0);
        fail.set(true);
        assertThrows(IllegalStateException.class, owner::rotate);
        assertTrue(keyStore.getKey(first).isPresent());
        assertThrows(IllegalStateException.class, () -> owner.seal(InteractionSpecification.newBuilder()));
        fail.set(false);
        owner.seal(InteractionSpecification.newBuilder());
        assertTrue(keyStore.getKey(first).isEmpty());
        assertEquals(2, kerl.getKeyState(owner.getIdentifier()).getSequenceNumber().intValue());
        owner.rotate();

        assertEquals(kerl.getKeyState(owner.getIdentifier()), replica.getKeyState(owner.getIdentifier()));
        assertEquals(4, replica.kerl(owner.getIdentifier()).size());
    }

    /**
     * Someone else has the current key and a majority of the replicas has what it wrote. The controller goes on from its
     * own events, also after a restart, and its rotation takes the place of the others.
     */
    @ParameterizedTest
    @CsvSource({ "memory,0", "memory,2", "database,0", "database,2" })
    public void theOwnerGoesOnFromItsOwnEvents(String kind, int own) throws Exception {
        var file = new java.io.File(keys, "keys");
        var kerl = kerl(kind);
        var stereotomy = new StereotomyImpl(keyStore(file), kerl, entropy);
        var owner = stereotomy.newIdentifier();
        var identifier = owner.getIdentifier();
        var key = keyStore(file).getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        for (int i = 0; i < own; i++) {
            owner.seal(InteractionSpecification.newBuilder());
        }
        var mine = kerl.kerl(identifier).stream().map(e -> e.event().hash(DigestAlgorithm.DEFAULT)).toList();

        var replicas = kerl(kind);
        replicas.append(kerl.getKeyEvent(owner.getLastEstablishmentEvent()));
        var previous = replicas.getKeyEvent(owner.getLastEstablishmentEvent());
        for (int i = 0; i < 3; i++) {
            var other = interaction(identifier, previous.getCoordinates(), previous.hash(DigestAlgorithm.DEFAULT), key,
                                    EventSeal.construct(identifier, DigestAlgorithm.DEFAULT.digest("thief"), 0));
            replicas.append(other);
            previous = other;
        }

        var again = new StereotomyImpl(keyStore(file), replicas, entropy).controlOf(identifier);
        assertThrows(InvalidKeyEventException.class, () -> again.seal(InteractionSpecification.newBuilder()));
        again.rotate();

        var after = replicas.kerl(identifier).stream().map(e -> e.event().hash(DigestAlgorithm.DEFAULT)).toList();
        assertEquals(own + 2, after.size());
        assertEquals(mine, after.subList(0, own + 1));
        again.seal(InteractionSpecification.newBuilder());
        assertEquals(own + 2, replicas.getKeyState(identifier).getSequenceNumber().intValue());
        again.rotate();
        assertEquals(own + 4, replicas.kerl(identifier).size());
    }

    /** What was sealed for a delegated identifier stays, whatever someone else has written after it */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void theSealOfADelegationStays(String kind) throws Exception {
        var keyStore = new MemKeyStore();
        var kerl = kerl(kind);
        var owner = new StereotomyImpl(keyStore, kerl, entropy).newIdentifier();
        var identifier = owner.getIdentifier();
        var key = keyStore.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        owner.newIdentifier(IdentifierSpecification.newBuilder());
        var seal = kerl.getKeyEvent(owner.getCoordinates());
        assertEquals(1, seal.getSequenceNumber().intValue());
        kerl.append(interaction(identifier, seal.getCoordinates(), seal.hash(DigestAlgorithm.DEFAULT), key,
                                EventSeal.construct(identifier, DigestAlgorithm.DEFAULT.digest("thief"), 0)));

        assertThrows(InvalidKeyEventException.class, () -> owner.seal(InteractionSpecification.newBuilder()));
        owner.rotate();
        assertEquals(2, kerl.getKeyState(identifier).getSequenceNumber().intValue());
        assertEquals(seal.toKeyEvent_(), kerl.kerl(identifier).get(1).event().toKeyEvent_());
        owner.newIdentifier(IdentifierSpecification.newBuilder());
        assertEquals(3, kerl.getKeyState(identifier).getSequenceNumber().intValue());
    }

    /** An honest log is not sent again with each rotation, as it can be long */
    @Test
    public void whatTheLogHasIsNotSentAgain() throws Exception {
        var batches = new java.util.concurrent.atomic.AtomicInteger();
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
                batches.incrementAndGet();
                return super.append(events, attachments);
            }
        };
        var owner = new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
        owner.seal(InteractionSpecification.newBuilder());
        owner.seal(InteractionSpecification.newBuilder());
        owner.rotate();
        assertEquals(0, batches.get());
        assertEquals(4, kerl.kerl(owner.getIdentifier()).size());
    }

    /** An interaction that reached only some replicas is one of the controller's own, and comes with what follows it */
    @ParameterizedTest
    @ValueSource(strings = { "seal", "rotate" })
    public void anUnconfirmedInteractionComesWithTheNextEvent(String next) throws Exception {
        var fail = new AtomicBoolean();
        var replica = new MemKERL(DigestAlgorithm.DEFAULT);
        var file = new java.io.File(keys, "keys");
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                replica.append(event);
                if (fail.get()) {
                    throw new IllegalStateException("too few replicas");
                }
                return super.append(event);
            }
        };
        var owner = new StereotomyImpl(keyStore(file), kerl, entropy).newIdentifier();
        var identifier = owner.getIdentifier();
        fail.set(true);
        assertThrows(IllegalStateException.class, () -> owner.seal(InteractionSpecification.newBuilder()));
        fail.set(false);
        assertEquals(1, kerl.kerl(identifier).size());

        var again = new StereotomyImpl(keyStore(file), kerl, entropy).controlOf(identifier);
        var seal = EventSeal.construct(identifier, DigestAlgorithm.DEFAULT.digest("next"), 0);
        if (next.equals("seal")) {
            again.seal(InteractionSpecification.newBuilder().addAllSeals(List.of(seal)));
        } else {
            again.rotate();
        }
        assertEquals(3, kerl.kerl(identifier).size());
        assertEquals(kerl.getKeyState(identifier), replica.getKeyState(identifier));
    }

    /** The keys that the handle had are forgotten then */
    @Test
    public void aHandleSignsAfterARotationThroughAnother() throws Exception {
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var handle = stereotomy.newIdentifier();
        var other = stereotomy.controlOf(handle.getIdentifier());
        for (int i = 0; i < 2; i++) {
            other.rotate();
            var signer = handle.getSigner();
            assertNotNull(signer);
            var message = ByteString.copyFromUtf8("message " + i);
            assertTrue(new Verifier.DefaultVerifier(kerl.getKeyState(handle.getIdentifier()).getKeys()).verify(
            signer.sign(message), message));
            assertEquals(other.getLastEstablishmentEvent(), handle.getLastEstablishmentEvent());
        }
        other.rotate();
        assertNotNull(handle.provision(java.time.Instant.now(), java.time.Duration.ofDays(1),
                                       com.hellblazer.delos.cryptography.SignatureAlgorithm.DEFAULT));
        assertEquals(other.getLastEstablishmentEvent(), handle.getLastEstablishmentEvent());
        handle.rotate();
        assertNotNull(other.getSigner());
    }

    /** Neither has reached the log, so the log does not have the event that the rotation follows */
    @Test
    public void anUnconfirmedRotationAfterAnUnconfirmedInteraction() throws Exception {
        var log = new Unreachable();
        var owner = new StereotomyImpl(new MemKeyStore(), log, entropy).newIdentifier();
        log.fail = true;
        assertThrows(IllegalStateException.class, () -> owner.seal(InteractionSpecification.newBuilder()));
        assertThrows(IllegalStateException.class, owner::rotate);
        assertThrows(IllegalStateException.class, owner::rotate);
        log.fail = false;
        owner.rotate();
        assertEquals(List.of("icp", "ixn", "rot"), ilks(log, owner.getIdentifier()));
        owner.seal(InteractionSpecification.newBuilder());
        assertEquals(4, log.kerl(owner.getIdentifier()).size());
    }

    /** What no log would take is not kept, as no rotation could follow it */
    @Test
    public void anInteractionThatIsNotPermittedDoesNotBlockTheRotation() throws Exception {
        var log = new Unreachable();
        var owner = new StereotomyImpl(new MemKeyStore(), log, entropy).newIdentifier(
        IdentifierSpecification.newBuilder().setEstablishmentEventsOnly());
        log.fail = true;
        assertThrows(InvalidKeyEventException.class, () -> owner.seal(InteractionSpecification.newBuilder()));
        log.fail = false;
        owner.rotate();
        assertEquals(List.of("icp", "rot"), ilks(log, owner.getIdentifier()));
    }

    /** A rotation has to bring those that the log does not have, in one message */
    @Test
    public void interactionsThatTheLogLacksAreLimited() throws Exception {
        var log = new Unreachable();
        var owner = new StereotomyImpl(new MemKeyStore(), log, entropy).newIdentifier();
        log.fail = true;
        for (int i = 0; i < 1_000; i++) {
            assertThrows(IllegalStateException.class, () -> owner.seal(InteractionSpecification.newBuilder()));
        }
        var refused = assertThrows(IllegalStateException.class,
                                   () -> owner.seal(InteractionSpecification.newBuilder()));
        assertTrue(refused.getMessage().startsWith("Too much"), refused.getMessage());
        log.fail = false;
        owner.rotate();
        assertEquals(1_002, log.kerl(owner.getIdentifier()).size());
    }

    /** A batch is not compared with the log again for each of its events */
    @Test
    public void aLongBatchIsComparedOnce() throws Exception {
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(new MemKeyStore(), source, entropy).newIdentifier();
        for (int i = 0; i < 100; i++) {
            owner.seal(InteractionSpecification.newBuilder());
        }
        owner.rotate();
        var events = source.kerl(owner.getIdentifier()).stream().map(KERL.EventWithAttachments::event).toList();
        var lookups = new java.util.concurrent.atomic.AtomicInteger();
        var log = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyEvent getKeyEvent(EventCoordinates coordinates) {
                lookups.incrementAndGet();
                return super.getKeyEvent(coordinates);
            }
        };
        log.append(events, List.of());
        log.append(events, List.of());
        assertEquals(102, log.kerl(owner.getIdentifier()).size());
        assertTrue(lookups.get() < 10 * events.size(), "lookups: " + lookups);
    }

    /** Only what differs is sent, however long the log is */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aRotationBringsOnlyWhatTheLogLacks(String kind) throws Exception {
        var keyStore = new MemKeyStore();
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(keyStore, source, entropy).newIdentifier();
        var identifier = owner.getIdentifier();
        var key = keyStore.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        for (int i = 0; i < 4; i++) {
            owner.seal(InteractionSpecification.newBuilder());
        }
        var own = source.kerl(identifier).stream().map(KERL.EventWithAttachments::event).toList();
        var sent = new java.util.ArrayList<Integer>();
        var log = kerl(kind);
        own.subList(0, 3).forEach(log::append);
        var last = own.get(2);
        for (int i = 0; i < 3; i++) {
            last = interaction(identifier, last.getCoordinates(), last.hash(DigestAlgorithm.DEFAULT), key,
                               EventSeal.construct(identifier, DigestAlgorithm.DEFAULT.digest("thief"), i));
            log.append(last);
        }
        var watched = (KERL.AppendKERL) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                                                                                 new Class<?>[] {
                                                                                 KERL.AppendKERL.class },
                                                                                 (_, method, args) -> {
                                                                                     if (method.getName().equals("append")
                                                                                     && args.length == 2) {
                                                                                         sent.add(
                                                                                         ((List<?>) args[0]).size());
                                                                                     }
                                                                                     return method.invoke(log, args);
                                                                                 });
        new StereotomyImpl(keyStore, watched, entropy).controlOf(identifier).rotate();
        assertEquals(List.of(3), sent);
        var events = log.kerl(identifier).stream().map(KERL.EventWithAttachments::event).toList();
        assertEquals(6, events.size());
        assertEquals(own.stream().map(KeyEvent::toKeyEvent_).toList(),
                     events.subList(0, 5).stream().map(KeyEvent::toKeyEvent_).toList());
    }

    /** Some replicas have the owner's interactions, and others those of someone else or none */
    @ParameterizedTest
    @CsvSource({ "true,1", "false,1", "true,40" })
    public void aRotationComesWhereTheReplicasDisagree(boolean head, int interactions) throws Exception {
        var disagree = new AtomicBoolean();
        var unanswered = new java.util.concurrent.atomic.AtomicInteger();
        var log = new MemKERL(DigestAlgorithm.DEFAULT);
        // the replicas themselves know what they have
        var read = reading(log, asked -> {
            if (disagree.get() && (asked instanceof EventCoordinates c ? c.getIlk().equals("ixn") : head)) {
                unanswered.incrementAndGet();
                throw new NoMajority();
            }
        });
        var owner = new StereotomyImpl(new MemKeyStore(), read, entropy).newIdentifier();
        for (int i = 0; i < interactions; i++) {
            owner.seal(InteractionSpecification.newBuilder());
        }
        disagree.set(true);
        owner.rotate();
        assertTrue(unanswered.get() <= 8, "asked: " + unanswered);
        disagree.set(false);
        assertEquals(interactions + 2, log.kerl(owner.getIdentifier()).size());
        assertEquals("rot", log.getKeyState(owner.getIdentifier()).getCoordinates().getIlk());
    }

    /** What the log has after an establishment event that it does not find may be of someone else */
    @Test
    public void nothingIsBuiltOnAHeadThatIsNotKnown() throws Exception {
        var keyStore = new MemKeyStore();
        var log = new MemKERL(DigestAlgorithm.DEFAULT);
        var owner = new StereotomyImpl(keyStore, log, entropy).newIdentifier();
        var identifier = owner.getIdentifier();
        var inception = log.getKeyEvent(owner.getCoordinates());
        var key = keyStore.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        log.append(interaction(identifier, inception.getCoordinates(), inception.hash(DigestAlgorithm.DEFAULT), key,
                               EventSeal.construct(identifier, DigestAlgorithm.DEFAULT.digest("thief"), 0)));
        var lost = (KERL.AppendKERL) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                                                                              new Class<?>[] { KERL.AppendKERL.class },
                                                                              (_, method, args) ->
                                                                              method.getName().equals("getKeyState")
                                                                              && args[0].equals(
                                                                              inception.getCoordinates()) ? null
                                                                                                          : method.invoke(
                                                                                                          log, args));
        var again = new StereotomyImpl(keyStore, lost, entropy).controlOf(identifier);
        assertThrows(IllegalStateException.class, () -> again.seal(InteractionSpecification.newBuilder()));
        assertEquals(2, log.kerl(identifier).size());
    }

    @Test
    public void anInteractionThatIsTooLargeIsNotKept() throws Exception {
        var keyStore = new MemKeyStore();
        var owner = new StereotomyImpl(keyStore, new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier();
        Seal seal = EventSeal.construct(owner.getIdentifier(), DigestAlgorithm.DEFAULT.digest("one"), 0);
        var large = InteractionSpecification.newBuilder().addAllSeals(Collections.nCopies(20_000, seal));
        assertThrows(IllegalStateException.class, () -> owner.seal(large));
        assertTrue(keyStore.getInteractions(owner.getIdentifier()).isEmpty());
        owner.rotate();
    }

    /** A log that is asked before each read of a key state */
    private static KERL.AppendKERL reading(KERL.AppendKERL log, java.util.function.Consumer<Object> asked) {
        return (KERL.AppendKERL) java.lang.reflect.Proxy.newProxyInstance(KerlForkTest.class.getClassLoader(),
                                                                          new Class<?>[] { KERL.AppendKERL.class },
                                                                          (_, method, args) -> {
                                                                              if (method.getName()
                                                                                        .equals("getKeyState")) {
                                                                                  asked.accept(args[0]);
                                                                              }
                                                                              return method.invoke(log, args);
                                                                          });
    }

    private static class NoMajority extends RuntimeException implements Unanswered {
    }

    private static InteractionSpecification.Builder sealOf(KeyEvent event) {
        return InteractionSpecification.newBuilder().addAllSeals(List.of(
        EventSeal.construct(event.getIdentifier(), event.hash(DigestAlgorithm.DEFAULT),
                            event.getSequenceNumber().longValue())));
    }

    /** The delegator may report its seal more than once, and the delegated identifier has gone on by then */
    @Test
    public void aRepeatedCommitLeavesWhatFollowsTheRotation() throws Exception {
        var log = new Unreachable();
        var keyStore = new MemKeyStore();
        var stereotomy = new StereotomyImpl(keyStore, log, entropy);
        var delegator = stereotomy.newIdentifier();
        var inception = stereotomy.newDelegatedIdentifier(delegator.getIdentifier(),
                                                          IdentifierSpecification.newBuilder());
        var sealed = delegator.seal(sealOf(inception));
        var seal = EventSeal.construct(sealed.getIdentifier(), sealed.getDigest(),
                                       sealed.getSequenceNumber().longValue());
        var delegated = stereotomy.commit(inception, ProtobufEventFactory.INSTANCE.attachment(inception,
                                                                                              new AttachmentImpl(
                                                                                              seal)));
        log.fail = true;
        assertThrows(IllegalStateException.class, () -> delegated.seal(InteractionSpecification.newBuilder()));
        log.fail = false;
        var rotation = delegated.delegateRotate(RotationSpecification.newBuilder());
        var commitment = ProtobufEventFactory.INSTANCE.attachment(rotation, new AttachmentImpl(seal));
        delegator.seal(sealOf(rotation));
        delegated.commit(rotation, commitment);
        assertEquals(List.of("dip", "ixn", "drt"), ilks(log, delegated.getIdentifier()));
        assertTrue(keyStore.getInteractions(delegated.getIdentifier()).isEmpty());

        delegated.seal(InteractionSpecification.newBuilder());
        delegated.commit(rotation, commitment);
        assertEquals(1, keyStore.getInteractions(delegated.getIdentifier()).size());
        delegated.seal(InteractionSpecification.newBuilder());
        assertEquals(List.of("dip", "ixn", "drt", "ixn", "ixn"), ilks(log, delegated.getIdentifier()));

        // nor what follows a later rotation
        var later = delegated.delegateRotate(RotationSpecification.newBuilder());
        delegator.seal(sealOf(later));
        delegated.commit(later, ProtobufEventFactory.INSTANCE.attachment(later, new AttachmentImpl(seal)));
        delegated.seal(InteractionSpecification.newBuilder());
        delegated.commit(rotation, commitment);
        assertEquals(1, keyStore.getInteractions(delegated.getIdentifier()).size());
        delegated.seal(InteractionSpecification.newBuilder());
        assertEquals(8, log.kerl(delegated.getIdentifier()).size());
    }

    private static List<String> ilks(KERL kerl, Identifier identifier) {
        return kerl.kerl(identifier).stream().map(e -> e.event().getIlk()).toList();
    }

    private static class Unreachable extends MemKERL {
        private volatile boolean fail;

        private Unreachable() {
            super(DigestAlgorithm.DEFAULT);
        }

        @Override
        public KeyState append(KeyEvent event) {
            if (fail) {
                throw new IllegalStateException("too few replicas");
            }
            return super.append(event);
        }

        @Override
        public List<KeyState> append(List<KeyEvent> events, List<AttachmentEvent> attachments) {
            if (fail) {
                throw new IllegalStateException("too few replicas");
            }
            return super.append(events, attachments);
        }
    }

    /** The same when the process that made the rotation has stopped, whatever it does first and whatever the rotation had */
    @ParameterizedTest
    @ValueSource(strings = { "seal", "rotate", "rotate with a specification" })
    public void anUnconfirmedRotationIsKeptOverARestart(String next) throws Exception {
        var fail = new AtomicBoolean();
        var replica = new MemKERL(DigestAlgorithm.DEFAULT);
        var file = new java.io.File(keys, "keys");
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                replica.append(event);
                if (fail.get()) {
                    throw new IllegalStateException("too few replicas");
                }
                return super.append(event);
            }
        };
        var owner = new StereotomyImpl(keyStore(file), kerl, entropy).newIdentifier();
        var first = KeyCoordinates.of(owner.getLastEstablishingEvent(), 0);
        fail.set(true);
        assertThrows(IllegalStateException.class, () -> owner.rotate(sealing("first")));
        fail.set(false);
        var rotation = replica.getKeyState(owner.getIdentifier());
        assertEquals(1, rotation.getSequenceNumber().intValue());

        var keyStore = keyStore(file);
        var restarted = new StereotomyImpl(keyStore, kerl, entropy).controlOf(owner.getIdentifier());
        switch (next) {
        case "seal" -> restarted.seal(InteractionSpecification.newBuilder());
        case "rotate" -> restarted.rotate();
        default -> restarted.rotate(sealing("second"));
        }

        assertNotNull(kerl.getKeyEvent(rotation.getCoordinates()), "the first rotation is not in the log");
        assertEquals(kerl.getKeyState(owner.getIdentifier()), replica.getKeyState(owner.getIdentifier()));
        assertTrue(keyStore.getKey(first).isEmpty(), "the replaced key is kept");
        // and it is over: another restart rotates once more
        var before = kerl.getKeyState(owner.getIdentifier()).getSequenceNumber().intValue();
        new StereotomyImpl(keyStore(file), kerl, entropy).controlOf(owner.getIdentifier()).rotate();
        assertEquals(before + 1, replica.getKeyState(owner.getIdentifier()).getSequenceNumber().intValue());
    }

    /** The end of a rotation by one handle does not take away the rotation of another that is not confirmed yet */
    @Test
    public void twoHandlesDoNotLoseAnUnconfirmedRotation() throws Exception {
        var replica = new MemKERL(DigestAlgorithm.DEFAULT);
        var file = new java.io.File(keys, "keys");
        var other = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var between = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                replica.append(event);
                if (Thread.currentThread() == other.get() && event.getSequenceNumber().intValue() == 2) {
                    throw new IllegalStateException("too few replicas");
                }
                var state = super.append(event);
                var next = between.getAndSet(null);
                if (next != null) {
                    next.run();
                }
                return state;
            }
        };
        var stereotomy = new StereotomyImpl(keyStore(file), kerl, entropy);
        var owner = stereotomy.newIdentifier();
        var second = stereotomy.controlOf(owner.getIdentifier());
        other.set(new Thread(() -> {
            second.rotate(sealing("second"));
        }));
        other.get().setUncaughtExceptionHandler((_, _) -> {
        });
        // the first rotation is in the log, and its handle has not gone on yet
        between.set(() -> {
            other.get().start();
            try {
                other.get().join(1_000);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        owner.rotate(sealing("first"));
        other.get().join(10_000);
        assertEquals(2, replica.getKeyState(owner.getIdentifier()).getSequenceNumber().intValue());
        assertEquals(1, kerl.getKeyState(owner.getIdentifier()).getSequenceNumber().intValue());

        other.set(null);
        new StereotomyImpl(keyStore(file), kerl, entropy).controlOf(owner.getIdentifier())
                                                         .seal(InteractionSpecification.newBuilder());
        assertEquals(3, kerl.getKeyState(owner.getIdentifier()).getSequenceNumber().intValue());
        assertEquals(kerl.getKeyState(owner.getIdentifier()), replica.getKeyState(owner.getIdentifier()));
    }

    private static RotationSpecification.Builder sealing(String content) {
        return RotationSpecification.newBuilder()
                                    .addAllSeals(List.of(Seal.DigestSeal.construct(DigestAlgorithm.DEFAULT.digest(content))));
    }

    /** What a process that starts reads from the file of the one before it */
    private static FileKeyStore keyStore(java.io.File file) throws Exception {
        var password = "foo".toCharArray();
        var keys = KeyStore.getInstance("jceks");
        if (file.exists()) {
            try (var in = new java.io.FileInputStream(file)) {
                keys.load(in, password);
            }
        } else {
            keys.load(null, password);
        }
        return new FileKeyStore(keys, () -> password, file);
    }

    /** Another may bring the first event, and the rotation after it, while this log checks the first */
    @Test
    public void aRepeatedInceptionDoesNotUndoARotation() throws Exception {
        var scenario = new Scenario("memory");
        var identifier = scenario.inception.getIdentifier();
        var rotation = scenario.kerl.getKeyEvent(scenario.owner.getCoordinates());
        var url = database() + ";LOCK_TIMEOUT=30000";
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var fast = new UniKERLDirect(connect(url), DigestAlgorithm.DEFAULT);
            var slow = new UniKERLDirect(connect(url), DigestAlgorithm.DEFAULT);
            var rotated = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>>();
            var inception = new com.hellblazer.delos.stereotomy.event.protobuf.InceptionEventImpl(
            scenario.inception.toKeyEvent_().getInception()) {
                @Override
                public com.hellblazer.delos.cryptography.JohnHancock getAuthentication() {
                    if (rotated.get() == null) {
                        rotated.set(executor.submit(() -> {
                            fast.append(scenario.inception);
                            fast.append(rotation);
                        }));
                        try {
                            rotated.get().get(3, TimeUnit.SECONDS);
                        } catch (java.util.concurrent.TimeoutException e) {
                            // it waits for this one, as it should
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    return super.getAuthentication();
                }
            };
            slow.append(inception);
            assertNotNull(rotated.get());
            rotated.get().get(60, TimeUnit.SECONDS);
            assertEquals(rotation.getCoordinates(), fast.getKeyState(identifier).getCoordinates());
        }
    }

    /** What a block does is undone together, so an alias must not commit it */
    @Test
    public void theAliasesDoNotCommit() throws Exception {
        var scenario = new Scenario("memory");
        var url = database();
        try (var connection = connect(url)) {
            connection.setAutoCommit(false);
            try (var append = connection.prepareCall("{ ? = call stereotomy.append(?, ?, ?) }")) {
                append.registerOutParameter(1, java.sql.Types.BINARY);
                append.setBytes(2, scenario.inception.getBytes());
                append.setString(3, scenario.inception.getIlk());
                append.setInt(4, DigestAlgorithm.DEFAULT.digestCode());
                append.execute();
                assertNotNull(append.getBytes(1));
            }
            var kerl = new UniKERLDirect(connection, DigestAlgorithm.DEFAULT);
            assertNotNull(kerl.getKeyState(scenario.inception.getIdentifier()));
            connection.rollback();
            assertNull(kerl.getKeyState(scenario.inception.getIdentifier()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aRotationCarriesItsSeals(String kind) throws Exception {
        var kerl = kerl(kind);
        var owner = new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
        var seal = Seal.DigestSeal.construct(DigestAlgorithm.DEFAULT.digest("sealed"));
        owner.rotate(RotationSpecification.newBuilder().addSeal(seal));
        var rotation = (com.hellblazer.delos.stereotomy.event.RotationEvent) kerl.getKeyEvent(owner.getCoordinates());
        assertEquals(List.of(seal.toSealed()), rotation.getSeals().stream().map(Seal::toSealed).toList());
    }

    @Test
    public void batchesInOppositeOrderDoNotBlockEachOther() throws Exception {
        var source = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), source, entropy);
        var url = database();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 25; i++) {
                var a = stereotomy.newIdentifier();
                var b = stereotomy.newIdentifier();
                var inceptions = List.of(source.getKeyEvent(a.getCoordinates()), source.getKeyEvent(b.getCoordinates()));
                a.seal(InteractionSpecification.newBuilder());
                b.seal(InteractionSpecification.newBuilder());
                var interactions = List.of(source.getKeyEvent(a.getCoordinates()),
                                           source.getKeyEvent(b.getCoordinates()));
                for (var batch : List.of(inceptions, interactions)) {
                    var barrier = new CyclicBarrier(2);
                    var results = List.of(batch, batch.reversed())
                                      .stream()
                                      .map(events -> executor.submit(() -> {
                                          var kerl = new UniKERLDirect(connect(url), DigestAlgorithm.DEFAULT);
                                          barrier.await(30, TimeUnit.SECONDS);
                                          return kerl.append(events, Collections.emptyList());
                                      }))
                                      .toList();
                    for (var result : results) {
                        assertEquals(2, result.get(60, TimeUnit.SECONDS).size(), "trial " + i);
                    }
                }
                var stored = new UniKERLDirect(connect(url), DigestAlgorithm.DEFAULT);
                assertEquals(source.getKeyState(a.getIdentifier()), stored.getKeyState(a.getIdentifier()));
                assertEquals(source.getKeyState(b.getIdentifier()), stored.getKeyState(b.getIdentifier()));
            }
        }
    }

    private static KeyEvent interaction(Identifier identifier, EventCoordinates previous, Digest prior, KeyPair key,
                                        Seal... seals) {
        return new ProtobufEventFactory().interaction(InteractionSpecification.newBuilder()
                                                                              .setPriorEventDigest(prior)
                                                                              .setLastEvent(previous)
                                                                              .setIdentifier(identifier)
                                                                              .addAllSeals(List.of(seals))
                                                                              .setSigner(
                                                                              new SignerImpl(key.getPrivate(),
                                                                                             ULong.MIN))
                                                                              .build());
    }

    @Test
    public void handleFollowsARecoveryRotation() throws Exception {
        var scenario = new Scenario("memory");
        var identifier = scenario.inception.getIdentifier();
        var rotation = scenario.kerl.getKeyEvent(scenario.owner.getCoordinates());
        var lagging = new MemKERL(DigestAlgorithm.DEFAULT);
        lagging.append(List.of(scenario.inception, scenario.oldInteraction, scenario.laterOldInteraction),
                       Collections.emptyList());
        var handle = new StereotomyImpl(scenario.ownerKeys, lagging, entropy).controlOf(identifier);

        lagging.append(rotation);
        handle.seal(InteractionSpecification.newBuilder());
        assertEquals(rotation.getCoordinates(), lagging.getKeyState(identifier).getLastEstablishmentEvent());
        assertEquals(2, lagging.getKeyState(identifier).getSequenceNumber().intValue());
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void handlesFollowTheLog(String kind) throws Exception {
        var kerl = kerl(kind);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var first = stereotomy.newIdentifier();
        var second = stereotomy.controlOf(first.getIdentifier());

        assertNotNull(first.newIdentifier(IdentifierSpecification.newBuilder()));
        assertEquals(kerl.getKeyState(first.getIdentifier()).getCoordinates(), first.getCoordinates());
        assertNotNull(first.newIdentifier(IdentifierSpecification.newBuilder()));
        second.seal(InteractionSpecification.newBuilder());
        first.rotate();
        second.rotate();
        first.seal(InteractionSpecification.newBuilder());

        assertEquals(6, kerl.getKeyState(first.getIdentifier()).getSequenceNumber().intValue());
    }

    @Test
    public void refusedRotationKeepsTheKeys() {
        refusedRotationKeepsTheKeys(event -> new InvalidKeyEventException("refused"));
        refusedRotationKeepsTheKeys(UnmetSigningThresholdException::new);
        refusedRotationKeepsTheKeys(UnmetWitnessThresholdException::new);
    }

    private void refusedRotationKeepsTheKeys(Function<KeyEvent, RuntimeException> refusal) {
        refusedRotationKeepsTheKeys(refusal, kerl -> kerl);
    }

    private void refusedRotationKeepsTheKeys(Function<KeyEvent, RuntimeException> refusal,
                                             Function<MemKERL, KERL.AppendKERL> through) {
        var refuse = new AtomicBoolean();
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                if (refuse.get()) {
                    throw refusal.apply(event);
                }
                return super.append(event);
            }
        };
        var stereotomy = new StereotomyImpl(new MemKeyStore(), through.apply(kerl), entropy);
        var identifier = stereotomy.newIdentifier();

        refuse.set(true);
        assertThrows(RuntimeException.class, identifier::rotate);
        assertThrows(RuntimeException.class,
                     () -> stereotomy.controlOf(identifier.getIdentifier()).rotate());
        refuse.set(false);

        identifier.seal(InteractionSpecification.newBuilder());
        identifier.rotate();
        assertEquals(2, kerl.getKeyState(identifier.getIdentifier()).getSequenceNumber().intValue());
    }

    @Test
    public void refusedRotationKeepsTheKeysBehindACache() {
        refusedRotationKeepsTheKeys(UnmetSigningThresholdException::new, MemKERL::cached);
        refusedRotationKeepsTheKeys(UnmetWitnessThresholdException::new, MemKERL::cached);
    }

    @Test
    public void handleIsFoundAfterARotation() {
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var identifier = stereotomy.newIdentifier();
        var bound = identifier.bind();
        var handles = new HashSet<Object>(List.of(identifier, bound));

        identifier.rotate();

        assertTrue(handles.contains(identifier));
        assertTrue(handles.contains(bound));
    }

    @Test
    public void identifierThatIsItsKeyIsNotRotated() {
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var identifier = stereotomy.newIdentifier(IdentifierSpecification.newBuilder().setBasic());

        assertThrows(IllegalStateException.class, identifier::rotate);
    }

    @Test
    public void cacheReportsRefusal() throws Exception {
        var scenario = new Scenario("memory");
        var cached = ((MemKERL) scenario.kerl).cached();

        assertThrows(InvalidKeyEventException.class, () -> cached.append(scenario.oldInteraction));
        assertThrows(InvalidKeyEventException.class,
                     () -> cached.append(List.of(scenario.oldInteraction), Collections.emptyList()));
    }

    /**
     * Whichever order a rotation and an interaction from the same state arrive in, the rotation ends up current
     */
    @Test
    public void rotationWinsARace() throws Exception {
        var url = database();
        try (var a = connect(url); var b = connect(url); var executor = Executors.newFixedThreadPool(2)) {
            var left = new UniKERLDirect(a, DigestAlgorithm.DEFAULT);
            var right = new UniKERLDirect(b, DigestAlgorithm.DEFAULT);
            for (int i = 0; i < 100; i++) {
                var scenario = new Scenario("memory");
                var rotation = scenario.kerl.getKeyEvent(scenario.owner.getCoordinates());
                left.append(scenario.inception);

                var start = new CyclicBarrier(2);
                var rotating = executor.submit(() -> {
                    start.await();
                    return left.append(rotation);
                });
                var interacting = executor.submit(() -> {
                    start.await();
                    return right.append(scenario.oldInteraction);
                });
                rotating.get(30, TimeUnit.SECONDS);
                try {
                    interacting.get(30, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    assertInstanceOf(InvalidKeyEventException.class, e.getCause());
                }
                assertEquals(rotation.getCoordinates(),
                             left.getKeyState(scenario.inception.getIdentifier()).getCoordinates(), "trial " + i);
            }
        }
    }

    private class Scenario {
        final KERL.AppendKERL kerl;
        final KeyEvent        inception;
        final KeyEvent        oldInteraction;
        final KeyEvent        laterOldInteraction;
        final KeyEvent        oldRotation;
        final ControlledIdentifier<?> owner;
        final StereotomyKeyStore      ownerKeys;

        Scenario(String kind) throws Exception {
            kerl = kerl(kind);
            var keyStore = new MemKeyStore();
            var elsewhere = new MemKERL(DigestAlgorithm.DEFAULT);
            var identifier = new StereotomyImpl(keyStore, elsewhere, entropy).newIdentifier();
            inception = elsewhere.getKeyEvent(identifier.getLastEstablishmentEvent());
            var third = new MemKERL(DigestAlgorithm.DEFAULT);
            third.append(inception);
            var thirdKeys = copy(keyStore, inception, elsewhere);

            identifier.seal(InteractionSpecification.newBuilder());
            oldInteraction = elsewhere.getKeyEvent(identifier.getCoordinates());
            identifier.seal(InteractionSpecification.newBuilder());
            laterOldInteraction = elsewhere.getKeyEvent(identifier.getCoordinates());

            // the two rotations of one inception share coordinates, and differ in their next keys
            var rotatedElsewhere = new StereotomyImpl(thirdKeys, third, entropy).controlOf(identifier.getIdentifier());
            var spec = RotationSpecification.newBuilder();
            kerl.append(inception);
            ownerKeys = copy(keyStore, inception, elsewhere);
            owner = new StereotomyImpl(ownerKeys, kerl, entropy).controlOf(identifier.getIdentifier());
            rotatedElsewhere.rotate(spec);
            oldRotation = third.getKeyEvent(rotatedElsewhere.getCoordinates());
            owner.rotate();
        }

        private StereotomyKeyStore copy(MemKeyStore keyStore, KeyEvent inception, KERL source) {
            var copy = new MemKeyStore();
            var state = source.getKeyState(inception.getCoordinates());
            var coordinates = KeyCoordinates.of((com.hellblazer.delos.stereotomy.event.EstablishmentEvent) inception, 0);
            copy.storeKey(coordinates, keyStore.getKey(coordinates).orElseThrow());
            copy.storeNextKey(coordinates, keyStore.getNextKey(coordinates).orElseThrow());
            return copy;
        }
    }
}
