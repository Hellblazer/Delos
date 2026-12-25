/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.db.UniKERLDirect;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.*;
import com.hellblazer.delos.stereotomy.event.protobuf.InceptionEventImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.InteractionEventImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.event.protobuf.RotationEventImpl;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.KeyConfigurationDigester;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbc.JdbcConnection;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;

/** What an event says of itself is what it is: its type, and the keys that may follow */
public class EventAdmissionTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private SecureRandom entropy;

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
    }

    /** The coordinates of an event name its type, so one of another type would take the place of the owner's event */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void anEventIsOfTheTypeItNames(String kind) throws Exception {
        var keys = new MemKeyStore();
        var source = new MemKERL(ALGORITHM);
        var owner = new StereotomyImpl(keys, source, entropy).newIdentifier();
        var key = keys.getKey(KeyCoordinates.of(owner.getLastEstablishingEvent(), 0)).orElseThrow();
        var inception = source.getKeyEvent(owner.getCoordinates());
        owner.rotate();
        var rotation = source.getKeyEvent(owner.getCoordinates());

        var kerl = kerl(kind);
        kerl.append(inception);
        for (var ilk : List.of("rot", "drt", "icp", "dip", "nan", "")) {
            var event = interaction(owner.getIdentifier(), inception, key, ilk);
            assertThrows(InvalidKeyEventException.class, () -> kerl.append(event), ilk);
            assertThrows(IllegalArgumentException.class, () -> ProtobufEventFactory.from(event.toKeyEvent_()), ilk);
            assertNull(ProtobufEventFactory.toKeyEvent(event.getBytes(), KeyEvent.INTERACTION_TYPE), ilk);
        }
        kerl.append(rotation);
        assertEquals(source.getKeyState(owner.getIdentifier()), kerl.getKeyState(owner.getIdentifier()));
        assertEquals(2, kerl.kerl(owner.getIdentifier()).size());

        owner.seal(InteractionSpecification.newBuilder());
        for (var event : source.kerl(owner.getIdentifier()).stream().map(e -> e.event()).toList()) {
            assertEquals(event, ProtobufEventFactory.toKeyEvent(event.getBytes(), event.getIlk()));
            assertEquals(event, ProtobufEventFactory.from(event.toKeyEvent_()));
        }
    }

    /** An identifier that commits to no next keys has its last ones: nobody can rotate it */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void withoutNextKeysThereIsNoRotation(String kind) throws Exception {
        var owned = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        var other = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        var inception = inception(owned, ALGORITHM);
        var identifier = inception.getIdentifier();
        assertTrue(inception.getNextKeysDigest().isEmpty());

        var kerl = kerl(kind);
        kerl.append(inception);
        assertTrue(kerl.getKeyState(identifier).getNextKeyConfigurationDigest().isEmpty());
        assertFalse(kerl.getKeyState(identifier).isTransferable());
        for (var key : List.of(owned, other)) {
            assertThrows(InvalidKeyEventException.class, () -> kerl.append(rotation(inception, key)));
        }
        assertEquals(List.of(owned.getPublic()), kerl.getKeyState(identifier).getKeys());
    }

    /** A rotation names what follows, so one of an identifier's witnesses can leave with it */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aRotationCanRemoveAWitness(String kind) throws Exception {
        var witnesses = Stream.generate(() -> SignatureAlgorithm.DEFAULT.generateKeyPair(entropy))
                              .limit(3)
                              .map(k -> new BasicIdentifier(k.getPublic()))
                              .toList();
        var specification = IdentifierSpecification.newBuilder();
        specification.setWitnesses(witnesses.subList(0, 2)).setWitnessThreshold(2);
        var owner = new StereotomyImpl(new MemKeyStore(), kerl(kind), entropy).newIdentifier(specification);

        owner.rotate(RotationSpecification.newBuilder().removeWitness(witnesses.get(0)));
        assertEquals(witnesses.subList(1, 2), owner.getWitnesses());
        assertEquals(1, owner.getWitnessThreshold());

        owner.rotate(RotationSpecification.newBuilder()
                                          .addWitnesses(witnesses.get(0), witnesses.get(2))
                                          .removeWitness(witnesses.get(0)));
        assertEquals(witnesses.subList(1, 3), owner.getWitnesses());

        assertThrows(InvalidKeyEventException.class,
                     () -> owner.rotate(RotationSpecification.newBuilder().removeWitness(witnesses.get(0))));
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void anEventCanHaveManySeals(String kind) throws Exception {
        var owner = new StereotomyImpl(new MemKeyStore(), kerl(kind), entropy).newIdentifier();
        var seals = IntStream.range(0, 1000)
                             .mapToObj(i -> (Seal) Seal.EventSeal.construct(owner.getIdentifier(),
                                                                            ALGORITHM.digest("seal " + i), i))
                             .toList();
        assertNotNull(owner.seal(InteractionSpecification.newBuilder().addAllSeals(seals)));
        assertEquals(1, owner.getSequenceNumber().intValue());
    }

    /** The database has a row that stands for no event, which has no state */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void nothingFollowsNoEvent(String kind) throws Exception {
        var kerl = kerl(kind);
        assertNull(kerl.getKeyState(EventCoordinates.NONE));
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void anIdentifierCanBeItsKey(String kind) throws Exception {
        var owner = new StereotomyImpl(new MemKeyStore(), kerl(kind), entropy).newIdentifier(
        IdentifierSpecification.newBuilder().setBasic());
        assertEquals(new BasicIdentifier(owner.getKeys().getFirst()), owner.getIdentifier());
    }

    @Test
    public void noKeysMatchNoCommitment() {
        var key = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy).getPublic();
        var threshold = SigningThreshold.unweighted(1);
        assertFalse(KeyConfigurationDigester.matches(threshold, List.of(key), Digest.NONE));
        assertTrue(KeyConfigurationDigester.matches(threshold, List.of(key),
                                                    KeyConfigurationDigester.digest(threshold, List.of(key),
                                                                                    ALGORITHM)));
    }

    /** Every statement has the same digest with the algorithm NONE */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void anIdentifierIsDerivedWithADigest(String kind) throws Exception {
        var event = inception(SignatureAlgorithm.DEFAULT.generateKeyPair(entropy), DigestAlgorithm.NONE);
        var kerl = kerl(kind);
        assertThrows(InvalidKeyEventException.class, () -> kerl.append(event));
    }

    private static KERL.AppendKERL kerl(String kind) throws Exception {
        if (kind.equals("memory")) {
            return new MemKERL(ALGORITHM);
        }
        var url = "jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID());
        var database = new H2Database();
        database.setConnection(
        new liquibase.database.jvm.JdbcConnection(new JdbcConnection(url, new Properties(), "", "", false)));
        try (var liquibase = new Liquibase("/stereotomy/initialize.xml", new ClassLoaderResourceAccessor(),
                                           database)) {
            liquibase.update((String) null);
        }
        return new UniKERLDirect(new JdbcConnection(url, new Properties(), "", "", false), ALGORITHM);
    }

    private static EventCommon.Builder common(KeyPair key, com.google.protobuf.ByteString signed) {
        JohnHancock signature = new SignerImpl(key.getPrivate(), ULong.MIN).sign(signed);
        return EventCommon.newBuilder().setAuthentication(signature.toSig());
    }

    private static KeyEvent interaction(Identifier identifier, KeyEvent previous, KeyPair key, String ilk) {
        var spec = InteractionSpec.newBuilder()
                                  .setHeader(Header.newBuilder()
                                                   .setSequenceNumber(previous.getSequenceNumber().longValue() + 1)
                                                   .setPriorEventDigest(previous.hash(ALGORITHM).toDigeste())
                                                   .setIdentifier(identifier.toIdent())
                                                   .setIlk(ilk))
                                  .build();
        return new InteractionEventImpl(InteractionEvent.newBuilder()
                                                        .setSpecification(spec)
                                                        .setCommon(common(key, spec.toByteString()).setPrevious(
                                                        previous.getCoordinates().toEventCoords()))
                                                        .build());
    }

    private static Establishment.Builder establishment(KeyPair key, Digest next) {
        return Establishment.newBuilder()
                            .setSigningThreshold(
                            com.hellblazer.delos.stereotomy.event.proto.SigningThreshold.newBuilder().setThreshold(1))
                            .addKeys(bs(key.getPublic()))
                            .setNextKeysDigest(next.toDigeste());
    }

    /** An inception without next keys, whose identifier is derived with the algorithm */
    private static InceptionEventImpl inception(KeyPair key, DigestAlgorithm algorithm) {
        var header = Header.newBuilder()
                           .setPriorEventDigest(Digest.NONE.toDigeste())
                           .setIdentifier(Identifier.NONE_IDENT)
                           .setIlk(KeyEvent.INCEPTION_TYPE);
        var statement = IdentifierSpec.newBuilder()
                                      .setHeader(header)
                                      .setEstablishment(establishment(key, Digest.NONE))
                                      .build();
        var identifier = new SelfAddressingIdentifier(algorithm.digest(statement.toByteString())).toIdent();
        var signed = statement.toBuilder().setHeader(header.setIdentifier(identifier)).build().toByteString();
        return new InceptionEventImpl(InceptionEvent.newBuilder()
                                                    .setIdentifier(identifier)
                                                    .setSpecification(statement)
                                                    .setCommon(common(key, signed))
                                                    .build());
    }

    private static KeyEvent rotation(KeyEvent previous, KeyPair key) {
        var spec = RotationSpec.newBuilder()
                               .setHeader(Header.newBuilder()
                                                .setSequenceNumber(1)
                                                .setPriorEventDigest(previous.hash(ALGORITHM).toDigeste())
                                                .setIdentifier(previous.getIdentifier().toIdent())
                                                .setIlk(KeyEvent.ROTATION_TYPE))
                               .setEstablishment(establishment(key, ALGORITHM.digest("next")))
                               .build();
        return new RotationEventImpl(RotationEvent.newBuilder()
                                                  .setSpecification(spec)
                                                  .setCommon(common(key, spec.toByteString()).setPrevious(
                                                  previous.getCoordinates().toEventCoords()))
                                                  .build());
    }
}
