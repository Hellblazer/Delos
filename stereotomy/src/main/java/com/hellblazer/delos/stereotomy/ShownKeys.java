/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.cryptography.cert.CertExtension;
import com.hellblazer.delos.stereotomy.event.DelegatedEstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedInceptionEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.InceptionEvent;
import com.hellblazer.delos.stereotomy.event.RotationEvent;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KeyEventWithAttachmentsContext;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.spec.KeyConfigurationDigester;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import com.hellblazer.delos.stereotomy.processing.KeyEventProcessor;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.DEROctetString;

import java.math.BigInteger;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;

/**
 * The establishment events that a certificate shows, up to the one with the keys that signed it. A peer that has not
 * heard of the last rotations yet would refuse the certificate otherwise, and it hears of them over the connection.
 * <p>
 * The events prove themselves without the interactions between them: each rotation is signed with the keys that the one
 * before commits to. They serve to accept the connection, and nothing is stored: a log is taken as a whole, see
 * {@link KnownKeys}.
 *
 * @author hal.hildebrand
 */
final class ShownKeys {
    // a UUID based identifier, which needs no registration
    private static final ASN1ObjectIdentifier EVENTS    = new ASN1ObjectIdentifier(
    "2.25.%s".formatted(new BigInteger("a3e0c6f25d1b4b7e9c484f0b7d6a15e2", 16)));
    /** In bytes. The JDK takes no TLS message with certificates that is longer than 32 KB */
    private static final int                  MAX_SHOWN = 16 * 1024;

    private ShownKeys() {
    }

    /** @return the last establishment events up to that of the state, as many as a certificate can show */
    static CertExtension of(KeyState state, KERL kerl) {
        var shown = new ArrayDeque<EstablishmentEvent>();
        var size = 0;
        for (var at = state.getLastEstablishmentEvent(); at != null; ) {
            if (!(kerl.getKeyEvent(at) instanceof EstablishmentEvent event)) {
                break;
            }
            size += event.toKeyEvent_().getSerializedSize();
            if (size > MAX_SHOWN) {
                break;
            }
            shown.addFirst(event);
            var before = event instanceof InceptionEvent ? null : kerl.getKeyState(event.getPrevious());
            at = before == null ? null : before.getLastEstablishmentEvent();
        }
        var events = KeyEventWithAttachmentsContext.newBuilder();
        shown.forEach(e -> events.addEvents(e.toKeyEvent_()));
        return new CertExtension(EVENTS, false, new DEROctetString(events.build().toByteArray()));
    }

    /** @return the events that the certificate shows, the first one first, or none */
    static List<EstablishmentEvent> in(X509Certificate certificate) throws CertificateException {
        var extension = certificate.getExtensionValue(EVENTS.getId());
        if (extension == null) {
            return List.of();
        }
        try {
            var value = ASN1OctetString.getInstance(ASN1OctetString.getInstance(extension).getOctets()).getOctets();
            return KeyEventWithAttachmentsContext.parseFrom(value)
                                                 .getEventsList()
                                                 .stream()
                                                 .map(e -> (EstablishmentEvent) ProtobufEventFactory.from(e))
                                                 .toList();
        } catch (InvalidProtocolBufferException | RuntimeException e) {
            throw new CertificateException("Cannot read the events that the certificate shows", e);
        }
    }

    /**
     * @param shown - the establishment events that a certificate shows
     * @param known - the last one known here, or null if the identifier is not known
     * @return the last one shown, if it goes on from the one known or, without one, from an inception
     */
    static Optional<EstablishmentEvent> last(Identifier identifier, List<EstablishmentEvent> shown,
                                             EstablishmentSeal known, DigestAlgorithm algorithm) {
        try {
            EstablishmentEvent last = null;
            for (var event : shown) {
                if (!identifier.equals(event.getIdentifier())) {
                    return Optional.empty();
                }
                if (last != null) {
                    if (!follows(event, last)) {
                        return Optional.empty();
                    }
                    last = event;
                } else if (known != null) {
                    last = known.equals(EstablishmentSeal.of(event, algorithm)) ? event : null;
                } else {
                    if (!(event instanceof InceptionEvent) || event instanceof DelegatedInceptionEvent) {
                        return Optional.empty();
                    }
                    new KeyEventProcessor(new MemKERL(algorithm)).process(event);
                    last = event;
                }
            }
            return Optional.ofNullable(last);
        } catch (RuntimeException e) { // whatever it is, they are not valid
            return Optional.empty();
        }
    }

    /**
     * @param known - the last one known here, or null if the identifier is not known
     * @return the last one shown, if the events are in order but events between the one known and the first are missing
     */
    static Optional<EstablishmentEvent> unproven(Identifier identifier, List<EstablishmentEvent> shown,
                                                 EstablishmentSeal known) {
        try {
            if (shown.isEmpty() || shown.getFirst().getSequenceNumber().longValue() <= (known == null ? 0
                                                                                                       : known.sequenceNumber())) {
                return Optional.empty();
            }
            EstablishmentEvent last = null;
            for (var event : shown) {
                if (!identifier.equals(event.getIdentifier()) || last != null && !follows(event, last)) {
                    return Optional.empty();
                }
                last = event;
            }
            return Optional.of(last);
        } catch (RuntimeException e) { // whatever it is, they are not valid
            return Optional.empty();
        }
    }

    private static boolean follows(EstablishmentEvent event, EstablishmentEvent last) {
        var signature = event.getAuthentication();
        // Only the log of its delegator shows whether a delegate has made the event, and no certificate has that. A log
        // refuses a rotation of a delegate that is not marked as one, so the event before tells too
        return event instanceof RotationEvent && !(event instanceof DelegatedRotationEvent)
        && !(last instanceof DelegatedEstablishmentEvent)
        && event.getSequenceNumber().compareTo(last.getSequenceNumber()) > 0 && last.getNextKeysDigest().isPresent()
        && KeyConfigurationDigester.matches(event.getSigningThreshold(), event.getKeys(), last.getNextKeysDigest().get())
        && signature.signatureCount() <= event.getKeys().size()
        && new DefaultVerifier(event.getKeys()).verify(event.getSigningThreshold(), signature, event.getSignedBytes());
    }
}
