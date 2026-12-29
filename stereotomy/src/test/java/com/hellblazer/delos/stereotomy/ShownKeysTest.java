/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.SigningThreshold;
import com.hellblazer.delos.cryptography.cert.BcX500NameDnImpl;
import com.hellblazer.delos.cryptography.cert.Certificates;
import com.hellblazer.delos.cryptography.ssl.ReplacedException;
import com.hellblazer.delos.cryptography.ssl.UnprovenException;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static com.hellblazer.delos.stereotomy.identifier.QualifiedBase64Identifier.qb64;
import static org.junit.jupiter.api.Assertions.*;

/** A certificate shows the rotations that led to the keys that signed it, so a peer that has not heard of them takes it */
public class ShownKeysTest {
    private MemKERL             copy;
    private KnownKeys           known;
    private Owner               owner;
    private StereotomyValidator validator;

    @BeforeEach
    public void before() throws Exception {
        copy = new MemKERL(DigestAlgorithm.DEFAULT);
        known = new KnownKeys(copy);
        owner = new Owner(1);
        validator = new StereotomyValidator(new Verifiers.DelegatedVerifiers(known));
    }

    @Test
    public void aRotationThatIsNotKnownIsShown() throws Exception {
        known.learn(owner.id.getIdentifier(), owner.log());
        var before = owner.certificate();
        validator.validate(before);
        for (int i = 0; i < 3; i++) {
            owner.id.seal(InteractionSpecification.newBuilder());
            owner.id.rotate();
        }
        var after = owner.certificate();
        validator.validate(after);
        validator.validate(before); // nothing was stored
        assertEquals(0, copy.getKeyState(owner.id.getIdentifier()).getSequenceNumber().intValue());

        known.learn(owner.id.getIdentifier(), owner.log());
        validator.validate(after);
        assertThrows(CertificateException.class, () -> validator.validate(before));
    }

    @Test
    public void oneThatIsNotKnownShowsAllFromItsInception() throws Exception {
        validator.validate(owner.certificate());
        owner.id.seal(InteractionSpecification.newBuilder());
        owner.id.rotate();
        validator.validate(owner.certificate());
        assertNull(copy.getKeyState(owner.id.getIdentifier()));

        var shown = ShownKeys.in(owner.certificate());
        assertEquals(2, shown.size());
        assertTrue(last(shown).isPresent());
        assertTrue(last(shown.subList(1, 2)).isEmpty(), "no inception");
        assertTrue(last(List.of(shown.get(0), shown.get(0))).isEmpty(), "twice the same");
        var other = ShownKeys.in(new Owner(2).certificate());
        assertTrue(last(other).isEmpty(), "of another");
        assertTrue(last(List.of(shown.get(0), other.get(0))).isEmpty(), "one of another");
    }

    /** The key was replaced with one that the event before does not commit to */
    @Test
    public void keysThatWereNotCommittedToAreRefused() throws Exception {
        known.learn(owner.id.getIdentifier(), owner.log());
        owner.id.rotate();
        owner.id.rotate();
        var shown = ShownKeys.in(owner.certificate());
        assertEquals(3, shown.size());
        assertTrue(last(shown).isPresent());
        assertTrue(last(List.of(shown.get(0), shown.get(2))).isEmpty());
    }

    /** Keys that are in use can be read by all, so what an event commits to has to be signed with them */
    @Test
    public void anEventWithAnotherCommitmentIsRefused() throws Exception {
        owner.id.rotate();
        var shown = ShownKeys.in(owner.certificate());
        var forged = DigestAlgorithm.DEFAULT.digest("the key of another").toDigeste();

        var rotation = shown.get(1).toKeyEvent_().toBuilder();
        rotation.getRotationBuilder().getSpecificationBuilder().getEstablishmentBuilder().setNextKeysDigest(forged);
        assertTrue(last(List.of(shown.get(0), event(rotation))).isEmpty());

        var inception = shown.get(0).toKeyEvent_().toBuilder();
        inception.getInceptionBuilder().getSpecificationBuilder().getEstablishmentBuilder().setNextKeysDigest(forged);
        assertTrue(last(List.of(event(inception))).isEmpty());
    }

    /** Two rotations at one place: the one that is known here counts */
    @Test
    public void anotherRotationInThePlaceOfTheKnownOneIsRefused() throws Exception {
        var other = new Owner(1);
        assertEquals(owner.id.getIdentifier(), other.id.getIdentifier());
        owner.id.rotate();
        other.entropy.setSeed(new byte[] { 9 });
        other.id.rotate();
        other.id.rotate();
        validator.validate(other.certificate());
        known.learn(owner.id.getIdentifier(), owner.log());
        validator.validate(owner.certificate());
        assertThrows(CertificateException.class, () -> validator.validate(other.certificate()));
    }

    /** A certificate has a limited size, and a peer that is not far behind needs the last ones */
    @Test
    public void theLastOnesAreShownOfALongLog() throws Exception {
        for (int i = 0; i < 100; i++) {
            owner.id.rotate();
        }
        known.learn(owner.id.getIdentifier(), owner.log());
        for (int i = 0; i < 5; i++) {
            owner.id.rotate();
        }
        var certificate = owner.certificate();
        assertTrue(certificate.getEncoded().length < 20 * 1024, "size: " + certificate.getEncoded().length);
        assertTrue(ShownKeys.in(certificate).size() < 105);
        validator.validate(certificate);
    }

    /** Whoever sees that asks for the log. Until then no call counts */
    @Test
    public void moreRotationsThanACertificateShowsLeaveItUnproven() throws Exception {
        var identifier = owner.id.getIdentifier();
        for (int i = 0; i < 60; i++) {
            owner.id.rotate();
        }
        var certificate = owner.certificate();
        for (var at : List.of("not known", "far behind")) {
            assertThrows(UnprovenException.class, () -> validator.validate(certificate), at);
            assertThrows(UnprovenException.class, () -> validator.validateAgain(certificate), at);
            assertThrows(UnprovenException.class, () -> validator.validateAgain(certificate), at);
            known.learn(identifier, KERL_.newBuilder().addEvents(owner.log().getEvents(0)).build());
        }
        known.learn(identifier, owner.log());
        validator.validateAgain(certificate);
        validator.validate(certificate);

        var shown = ShownKeys.in(certificate);
        assertTrue(ShownKeys.unproven(identifier, shown, null).isPresent());
        assertTrue(ShownKeys.unproven(identifier, List.of(), null).isEmpty());
        assertTrue(ShownKeys.unproven(new Owner(2).id.getIdentifier(), shown, null).isEmpty());
        assertTrue(ShownKeys.unproven(identifier, List.of(shown.get(0), shown.get(2)), null).isEmpty());
        assertTrue(ShownKeys.unproven(identifier, shown, known.establishment(identifier).orElseThrow()).isEmpty(),
                   "nothing is missing");
    }

    /** Anyone can show the events of another */
    @Test
    public void theLastEventShownHasToHaveSignedTheCertificate() throws Exception {
        for (int i = 0; i < 60; i++) {
            owner.id.rotate();
        }
        var before = owner.certificate();
        owner.id.rotate();
        var after = ShownKeys.in(owner.certificate());
        var mixed = new StereotomyValidator(new Verifiers.DelegatedVerifiers(known) {
            @Override
            public Optional<com.hellblazer.delos.cryptography.Verifier> unproven(
            com.hellblazer.delos.stereotomy.identifier.Identifier identifier, List<EstablishmentEvent> shown) {
                return super.unproven(identifier, after);
            }
        });
        var refused = assertThrows(CertificateException.class, () -> mixed.validate(before));
        assertFalse(refused instanceof UnprovenException);
    }

    /** Only the log of its delegator tells which rotations are those of a delegate, so a certificate does not */
    @Test
    public void theRotationsOfADelegateAreNotTakenFromItsCertificate() throws Exception {
        var delegated = owner.id.newIdentifier(IdentifierSpecification.newBuilder());
        var before = certificate(delegated);
        assertThrows(CertificateException.class, () -> validator.validate(before)); // nothing is known of it
        var knowing = new StereotomyValidator(new Verifiers.DelegatedVerifiers(new KnownKeys(owner.kerl)));
        knowing.validate(before);

        var inception = (EstablishmentEvent) owner.kerl.getKeyEvent(delegated.getCoordinates());
        var rotation = delegated.delegateRotate(RotationSpecification.newBuilder());
        assertTrue(ShownKeys.last(delegated.getIdentifier(), List.of(inception, (EstablishmentEvent) rotation),
                                  EstablishmentSeal.of(inception, DigestAlgorithm.DEFAULT), DigestAlgorithm.DEFAULT)
                            .isEmpty());

        StereotomyTests.rotate(owner.id, delegated, RotationSpecification.newBuilder());
        knowing.validate(certificate(delegated));
        assertThrows(CertificateException.class, () -> knowing.validate(before));
    }

    /** Its log refuses a rotation that is not marked as that of a delegate, and so no certificate shows one */
    @Test
    public void aRotationOfADelegateThatIsNotMarkedAsOneIsNotTaken() throws Exception {
        var delegated = owner.id.newIdentifier(IdentifierSpecification.newBuilder());
        var identifier = delegated.getIdentifier();
        var inception = (EstablishmentEvent) owner.kerl.getKeyEvent(delegated.getCoordinates());
        var next = owner.keys.getNextKey(KeyCoordinates.of(inception, 0)).orElseThrow();
        var state = owner.kerl.getKeyState(identifier);
        var rotation = ProtobufEventFactory.INSTANCE.rotation(
        RotationSpecification.newBuilder()
                             .setSigningThreshold(SigningThreshold.unweighted(1))
                             .setIdentifier(identifier)
                             .setDigestAlgorithm(DigestAlgorithm.DEFAULT)
                             .setCurrentCoords(state.getCoordinates())
                             .setCurrentDigest(state.getDigest())
                             .setKey(next.getPublic())
                             .setNextKeys(List.of(next.getPublic()))
                             .setSigner(new SignerImpl(next.getPrivate(), ULong.valueOf(0)))
                             .build(), false);
        assertThrows(InvalidKeyEventException.class, () -> owner.kerl.append(rotation));
        assertTrue(ShownKeys.last(identifier, List.of(inception, rotation),
                                  EstablishmentSeal.of(inception, DigestAlgorithm.DEFAULT), DigestAlgorithm.DEFAULT)
                            .isEmpty());
    }

    /** The connections stay open, and each call asks */
    @Test
    public void aCertificateEndsWithItsKeys() throws Exception {
        var certificate = owner.certificate();
        validator.validateAgain(certificate); // nothing is known of the owner
        known.learn(owner.id.getIdentifier(), owner.log());
        validator.validateAgain(certificate);
        owner.id.rotate();
        validator.validateAgain(certificate);
        known.learn(owner.id.getIdentifier(), owner.log());
        assertThrows(CertificateException.class, () -> validator.validateAgain(certificate));
        assertThrows(CertificateException.class, () -> validator.validateAgain(certificate));
        validator.validateAgain(owner.certificate());
    }

    /** A server lets a client connect whose keys were replaced. What it knew then can be gone before the first call */
    @Test
    public void aForgedCertificateDoesNotCountOnceTheIdentifierIsForgotten() throws Exception {
        var identifier = owner.id.getIdentifier();
        owner.id.rotate();
        var knowing = new KnownKeys(new MemKERL(DigestAlgorithm.DEFAULT), (_, _) -> FirstSight.Verdict.TAKE);
        assertEquals(FirstSight.Verdict.TAKE, knowing.meet(identifier, owner.log(), _ -> true));

        // an inception with the keys of another, which names the identifier
        var other = new Owner(2);
        var inception = ShownKeys.in(other.certificate()).getFirst().toKeyEvent_().toBuilder();
        inception.getInceptionBuilder().setIdentifier(identifier.toIdent());
        var renamed = event(inception);
        var shown = ShownKeys.of(other.id, new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyEvent getKeyEvent(EventCoordinates coordinates) {
                return renamed;
            }
        });
        var pair = SignatureAlgorithm.DEFAULT.generateKeyPair(other.entropy);
        var signature = other.id.getSigner().sign(qb64(new BasicIdentifier(pair.getPublic())));
        var encoder = Base64.getUrlEncoder().withoutPadding();
        var name = new BcX500NameDnImpl("UID=%s, DC=%s".formatted(
        encoder.encodeToString(identifier.toIdent().toByteArray()),
        encoder.encodeToString(signature.toSig().toByteArray())));
        var forged = Certificates.selfSign(false, name, pair, Instant.now(), Instant.now().plusSeconds(600),
                                           List.of(shown));

        var server = new StereotomyValidator(new Verifiers.DelegatedVerifiers(knowing));
        assertThrows(ReplacedException.class, () -> server.validate(forged));
        // a view has not taken it in, and the logs of others have come in its place
        var forgotten = new StereotomyValidator(new Verifiers.DelegatedVerifiers(known));
        assertThrows(CertificateException.class, () -> forgotten.validateAgain(forged));
        forgotten.validateAgain(owner.certificate());
    }

    private static EstablishmentEvent event(KeyEvent_.Builder event) {
        return (EstablishmentEvent) ProtobufEventFactory.from(event.build());
    }

    private Optional<EstablishmentEvent> last(List<EstablishmentEvent> shown) {
        return ShownKeys.last(owner.id.getIdentifier(), shown, null, DigestAlgorithm.DEFAULT);
    }

    private static X509Certificate certificate(ControlledIdentifier<?> id) {
        return id.provision(Instant.now(), Duration.ofHours(1), SignatureAlgorithm.DEFAULT).getX509Certificate();
    }

    @Test
    public void aCertificateCountsInItsTimeOnly() throws Exception {
        known.learn(owner.id.getIdentifier(), owner.log());
        var certificate = owner.certificate();
        var begin = certificate.getNotBefore().toInstant();
        var end = certificate.getNotAfter().toInstant();
        var skew = StereotomyValidator.CLOCK_SKEW;

        for (var when : List.of(begin, end, begin.minus(skew), end.plus(skew))) {
            var at = at(when);
            at.validate(certificate);
            at.validateAgain(certificate);
        }
        var early = at(begin.minus(skew).minusSeconds(1));
        assertThrows(CertificateNotYetValidException.class, () -> early.validate(certificate));
        assertThrows(CertificateNotYetValidException.class, () -> early.validateAgain(certificate));
        var late = at(end.plus(skew).plusSeconds(1));
        assertThrows(CertificateExpiredException.class, () -> late.validate(certificate));
        assertThrows(CertificateExpiredException.class, () -> late.validateAgain(certificate));
    }

    /** What was found when the connection was made is kept, but not for longer than the certificate is valid */
    @Test
    public void aConnectionEndsWithItsCertificate() throws Exception {
        known.learn(owner.id.getIdentifier(), owner.log());
        var certificate = owner.certificate();
        var now = new AtomicReference<>(certificate.getNotBefore().toInstant());
        var clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Instant instant() {
                return now.get();
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };
        var validator = new StereotomyValidator(known, clock);
        validator.validateAgain(certificate);
        now.set(certificate.getNotAfter().toInstant().plus(StereotomyValidator.CLOCK_SKEW).plusSeconds(1));
        assertThrows(CertificateExpiredException.class, () -> validator.validateAgain(certificate));
    }

    private StereotomyValidator at(Instant when) {
        return new StereotomyValidator(known, Clock.fixed(when, ZoneOffset.UTC));
    }

    /** Those with one seed have the same identifier and the same next key */
    private static class Owner {
        private final SecureRandom                                   entropy;
        private final ControlledIdentifier<SelfAddressingIdentifier> id;
        private final MemKERL                                        kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        private final MemKeyStore                                    keys = new MemKeyStore();

        private Owner(int seed) throws Exception {
            entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 6, (byte) seed });
            id = new StereotomyImpl(keys, kerl, entropy).newIdentifier();
        }

        private X509Certificate certificate() {
            return ShownKeysTest.certificate(id);
        }

        private KERL_ log() {
            var log = KERL_.newBuilder();
            kerl.kerl(id.getIdentifier()).stream().map(KERL.EventWithAttachments::toKeyEvente).forEach(log::addEvents);
            return log.build();
        }
    }
}
