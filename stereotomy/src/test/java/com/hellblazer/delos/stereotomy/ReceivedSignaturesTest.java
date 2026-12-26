/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.stereotomy.db.UniKERLDirect;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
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
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Anybody can bring a signature to a log, and it must not cost the log a good one */
public class ReceivedSignaturesTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private SecureRandom   entropy;
    private MemKERL        source;
    private StereotomyImpl stereotomy;

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        source = new MemKERL(ALGORITHM);
        stereotomy = new StereotomyImpl(new MemKeyStore(), source, entropy);
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aGoodEndorsementStays(String kind) throws Exception {
        var witness = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        var event = witnessed(witness);
        var good = sign(witness, event);
        var junk = sign(SignatureAlgorithm.DEFAULT.generateKeyPair(entropy), event);

        var kerl = kerl(kind);
        kerl.append(event);
        endorse(kerl, event, junk);
        endorse(kerl, event, good);
        assertEquals(Map.of(0, good), kerl.getAttachment(event.getCoordinates()).endorsements(),
                     "a false one shuts out the good one");
        endorse(kerl, event, junk);
        assertEquals(Map.of(0, good), kerl.getAttachment(event.getCoordinates()).endorsements(),
                     "a false one replaces the good one");
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void whatCameBeforeTheEventGivesWay(String kind) throws Exception {
        var witness = SignatureAlgorithm.DEFAULT.generateKeyPair(entropy);
        var event = witnessed(witness);
        var good = sign(witness, event);

        var kerl = kerl(kind);
        endorse(kerl, event, sign(SignatureAlgorithm.DEFAULT.generateKeyPair(entropy), event));
        kerl.append(event);
        endorse(kerl, event, good);
        assertEquals(Map.of(0, good), kerl.getAttachment(event.getCoordinates()).endorsements());
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aGoodValidationStays(String kind) throws Exception {
        var validator = stereotomy.newIdentifier();
        var another = stereotomy.newIdentifier();
        var event = source.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
        var good = validator.getSigner().sign(event.getSignedBytes());
        var junk = another.getSigner().sign(event.getSignedBytes());
        var by = validator.getCoordinates();

        var kerl = kerl(kind);
        kerl.append(source.getKeyEvent(by));
        kerl.append(event);
        kerl.appendValidations(event.getCoordinates(), Map.of(by, junk));
        kerl.appendValidations(event.getCoordinates(), Map.of(by, good));
        assertEquals(Map.of(by, good), kerl.getValidations(event.getCoordinates()));
        kerl.appendValidations(event.getCoordinates(), Map.of(by, junk));
        assertEquals(Map.of(by, good), kerl.getValidations(event.getCoordinates()));

        // and one by another validator is added to it
        kerl.appendValidations(event.getCoordinates(), Map.of(another.getCoordinates(), junk));
        assertEquals(Map.of(by, good, another.getCoordinates(), junk), kerl.getValidations(event.getCoordinates()));
    }

    /** Nothing can tell a false one from the good one here, and whoever has the good one can bring it again */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aFalseValidationByAnUnknownValidatorCanBePutRight(String kind) throws Exception {
        var validator = stereotomy.newIdentifier();
        var event = source.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
        var good = validator.getSigner().sign(event.getSignedBytes());
        var junk = stereotomy.newIdentifier().getSigner().sign(event.getSignedBytes());
        var by = validator.getCoordinates();

        var kerl = kerl(kind);
        kerl.append(event);
        kerl.appendValidations(event.getCoordinates(), Map.of(by, junk));
        kerl.appendValidations(event.getCoordinates(), Map.of(by, good));
        assertEquals(Map.of(by, good), kerl.getValidations(event.getCoordinates()));
    }

    /** Anybody can change the number of a signature, and leave out those that the threshold does not need */
    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void ofTwoGoodOnesAllKeepTheSame(String kind) throws Exception {
        var keys = List.of(SignatureAlgorithm.DEFAULT.generateKeyPair(entropy),
                           SignatureAlgorithm.DEFAULT.generateKeyPair(entropy),
                           SignatureAlgorithm.DEFAULT.generateKeyPair(entropy));
        var specification = IdentifierSpecification.newBuilder();
        specification.setKeys(keys.stream().map(KeyPair::getPublic).toList())
                     .setSigningThreshold(SigningThreshold.unweighted(1))
                     .setNextKeys(List.of(SignatureAlgorithm.DEFAULT.generateKeyPair(entropy).getPublic()))
                     .setSigner(new SignerImpl(keys.stream().map(KeyPair::getPrivate).toList(), ULong.MIN));
        var validator = ProtobufEventFactory.INSTANCE.inception(
        Identifier.NONE, specification.build());
        var event = source.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
        var coords = event.getCoordinates().toEventCoords();
        var by = validator.getCoordinates();

        var whole = new SignerImpl(keys.stream().map(KeyPair::getPrivate).toList(), ULong.MIN).sign(
        event.getSignedBytes());
        var first = new JohnHancock(whole.getAlgorithm(), new byte[][] { whole.getBytes()[0], {}, {} },
                                    ULong.valueOf(7));
        var second = new JohnHancock(whole.getAlgorithm(), new byte[][] { {}, whole.getBytes()[1],
                                                                                 whole.getBytes()[2] }, ULong.MIN);
        var numbered = new JohnHancock(whole.getAlgorithm(), whole.getBytes(), ULong.valueOf(9));

        var one = kerl(kind);
        var other = kerl(kind);
        for (var kerl : List.of(one, other)) {
            kerl.append(validator);
            kerl.append(event);
        }
        List.of(first, second).forEach(s -> one.appendValidations(event.getCoordinates(), Map.of(by, s)));
        List.of(second, first).forEach(s -> other.appendValidations(event.getCoordinates(), Map.of(by, s)));
        assertEquals(Map.of(by, second), one.getValidations(event.getCoordinates()), "not the one with more signatures");
        assertEquals(new ProtoKERLAdapter(one).getValidations(coords), new ProtoKERLAdapter(other).getValidations(coords));

        List.of(whole, first).forEach(s -> one.appendValidations(event.getCoordinates(), Map.of(by, s)));
        List.of(numbered, second).forEach(s -> other.appendValidations(event.getCoordinates(), Map.of(by, s)));
        assertEquals(Map.of(by, whole), one.getValidations(event.getCoordinates()));
        assertEquals(new ProtoKERLAdapter(one).getValidations(coords), new ProtoKERLAdapter(other).getValidations(coords));
    }

    /** Members answer a read alike, whatever order they got things in */
    @Test
    public void theOrderOfArrivalDoesNotShow() throws Exception {
        var event = source.getKeyEvent(stereotomy.newIdentifier().getCoordinates());
        var coords = event.getCoordinates().toEventCoords();
        var validators = List.of(stereotomy.newIdentifier(), stereotomy.newIdentifier(), stereotomy.newIdentifier(),
                                 stereotomy.newIdentifier(), stereotomy.newIdentifier());
        var seals = validators.stream()
                              .map(v -> (Seal) Seal.EventSeal.construct(v.getIdentifier(), v.getDigest(), 0L))
                              .toList();
        var one = kerl("database");
        var other = kerl("database");
        for (var kerl : List.of(one, other)) {
            kerl.append(event);
            for (int i = 0; i < validators.size(); i++) {
                int at = kerl == one ? i : validators.size() - 1 - i;
                var v = validators.get(at);
                kerl.appendValidations(event.getCoordinates(),
                                       Map.of(v.getCoordinates(), v.getSigner().sign(event.getSignedBytes())));
                kerl.append(List.of(
                ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(seals.get(at)))));
            }
        }
        var a = new ProtoKERLAdapter(one);
        var b = new ProtoKERLAdapter(other);
        assertEquals(5, a.getValidations(coords).getValidationsCount());
        assertEquals(a.getValidations(coords), b.getValidations(coords));
        assertEquals(5, a.getAttachment(coords).getSealsCount());
        assertEquals(a.getAttachment(coords), b.getAttachment(coords));
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void aLogWithInteractionsCanBeAppended(String kind) throws Exception {
        var owner = stereotomy.newIdentifier();
        owner.seal(InteractionSpecification.newBuilder());
        owner.rotate();
        var log = new ProtoKERLAdapter(source).getKERL(owner.getIdentifier().toIdent());
        assertEquals(3, log.getEventsCount());

        var kerl = kerl(kind);
        assertEquals(3, new ProtoKERLAdapter(kerl).append(log).size());
        assertEquals(source.getKeyState(owner.getIdentifier()), kerl.getKeyState(owner.getIdentifier()));
    }

    @ParameterizedTest
    @ValueSource(strings = { "memory", "database" })
    public void whatIsNotThereHasNoState(String kind) throws Exception {
        var unknown = stereotomy.newIdentifier();
        var kerl = kerl(kind);
        assertNull(kerl.getKeyStateWithAttachments(unknown.getCoordinates()));
        assertNull(kerl.getKeyStateWithEndorsementsAndValidations(unknown.getCoordinates()));
        assertNull(kerl.getVerifier(new KeyCoordinates(unknown.getCoordinates(), 0)));

        kerl.append(source.getKeyEvent(unknown.getCoordinates()));
        assertNotNull(kerl.getKeyStateWithEndorsementsAndValidations(unknown.getCoordinates()));
        assertNotNull(kerl.getVerifier(new KeyCoordinates(unknown.getCoordinates(), 0)));
        assertNull(kerl.getVerifier(new KeyCoordinates(unknown.getCoordinates(), 1)));
    }

    private KeyEvent witnessed(KeyPair witness) {
        var specification = IdentifierSpecification.newBuilder();
        specification.setWitnesses(List.of(new BasicIdentifier(witness.getPublic()))).setWitnessThreshold(1);
        return source.getKeyEvent(stereotomy.newIdentifier(specification).getCoordinates());
    }

    private static JohnHancock sign(KeyPair key, KeyEvent event) {
        return new SignerImpl(key.getPrivate(), ULong.MIN).sign(event.getSignedBytes());
    }

    private static void endorse(KERL.AppendKERL kerl, KeyEvent event, JohnHancock signature) {
        kerl.append(List.of(
        ProtobufEventFactory.INSTANCE.attachment(event, new AttachmentImpl(Map.of(0, signature)))));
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
}
