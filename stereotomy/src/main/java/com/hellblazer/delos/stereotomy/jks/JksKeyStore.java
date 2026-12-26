/*
 * Copyright (c) 2022, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy.jks;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import com.hellblazer.delos.cryptography.cert.BcX500NameDnImpl;
import com.hellblazer.delos.cryptography.cert.CertExtension;
import com.hellblazer.delos.cryptography.cert.Certificates;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.stereotomy.KeyCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyKeyStore;
import com.hellblazer.delos.stereotomy.event.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.InteractionEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.RotationEvent;
import com.hellblazer.delos.stereotomy.event.protobuf.AttachmentEventImpl;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KeyEventWithAttachmentsContext;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.DEROctetString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static com.hellblazer.delos.cryptography.QualifiedBase64.qb64;
import static com.hellblazer.delos.stereotomy.identifier.QualifiedBase64Identifier.qb64;

/**
 * Keeps the keys in a Java key store, in memory. They outlive the process only if whoever made the key store saves it:
 * {@link FileKeyStore} does so with every change.
 *
 * @author hal.hildebrand
 */
public class JksKeyStore implements StereotomyKeyStore {
    private static final Logger log = LoggerFactory.getLogger(JksKeyStore.class);

    // the extension that holds events, a UUID based identifier that needs no registration
    private static final ASN1ObjectIdentifier EVENTS = new ASN1ObjectIdentifier(
    "2.25.%s".formatted(new BigInteger("5b1c8e0c7d0f4c36a7f29d4e61b83f20", 16)));

    protected final KeyStore               keyStore;
    protected final Supplier<char[]>       passwordProvider;
    private final   Lock                   lock = new ReentrantLock();
    private final   Cache<String, KeyPair> cached;

    public JksKeyStore(KeyStore keyStore, Supplier<char[]> passwordProvider) {
        this.keyStore = keyStore;
        this.passwordProvider = passwordProvider;
        cached = Caffeine.newBuilder()
                         .maximumSize(4)
                         .expireAfterWrite(Duration.ofMinutes(10))
                         .removalListener(
                         (String alias, KeyPair ks, RemovalCause cause) -> log.trace("KeyPair was removed ({})", cause))
                         .build();
    }

    public static String coordinateOrdering(KeyCoordinates coords) {
        var eventCoords = coords.getEstablishmentEvent();
        return qb64(eventCoords.getIdentifier()) + ':' + eventCoords.getSequenceNumber() + ':' + qb64(
        eventCoords.getDigest()) + ":" + coords.getKeyIndex();
    }

    private static String current(KeyCoordinates keyCoordinates) {
        return String.format("%s:%s", coordinateOrdering(keyCoordinates), "0");
    }

    private static String interactions(Identifier identifier) {
        return qb64(identifier) + ":interactions";
    }

    private static String unconfirmed(Identifier identifier) {
        return qb64(identifier) + ":unconfirmed";
    }

    private static String next(KeyCoordinates keyCoordinates) {
        return String.format("%s:%s", coordinateOrdering(keyCoordinates), "1");
    }

    @Override
    public Optional<KeyPair> getKey(String alias) {
        return get(alias, null);
    }

    @Override
    public Optional<KeyPair> getKey(KeyCoordinates keyCoordinates) {
        return get(current(keyCoordinates), keyCoordinates);
    }

    @Override
    public Optional<KeyPair> getNextKey(KeyCoordinates keyCoordinates) {
        return get(next(keyCoordinates), keyCoordinates);
    }

    @Override
    public void removeKey(KeyCoordinates keyCoordinates) {
        try {
            keyStore.deleteEntry(current(keyCoordinates));
            cached.invalidate(current(keyCoordinates));
        } catch (KeyStoreException e) {
            throw new IllegalStateException("Error deleting current: " + keyCoordinates, e);
        }
    }

    @Override
    public void removeKey(String alias) {
        try {
            keyStore.deleteEntry(alias);
            cached.invalidate(alias);
        } catch (KeyStoreException e) {
            throw new IllegalStateException("Error deleting: " + alias, e);
        }
    }

    @Override
    public void removeNextKey(KeyCoordinates keyCoordinates) {
        try {
            keyStore.deleteEntry(next(keyCoordinates));
            cached.invalidate(next(keyCoordinates));
        } catch (KeyStoreException e) {
            throw new IllegalStateException("Error deleting next: " + keyCoordinates, e);
        }
    }

    public void storeKey(final String alias, KeyPair keyPair) {
        BcX500NameDnImpl dn = new BcX500NameDnImpl("CN=noop");
        BigInteger sn = BigInteger.valueOf(Long.MAX_VALUE);
        var notBefore = Instant.now();
        var notAfter = Instant.now().plusSeconds(2_000_000_000);
        List<CertExtension> extensions = Collections.emptyList();
        X509Certificate selfSignedCert = Certificates.selfSign(true, dn, sn, keyPair, notBefore, notAfter, extensions);
        // Clone password so we can safely clear our copy without affecting the provider
        char[] password = passwordProvider.get().clone();
        try {
            keyStore.setKeyEntry(alias, keyPair.getPrivate(), password,
                                 new Certificate[] { selfSignedCert });
            cached.invalidate(alias);
        } catch (KeyStoreException e) {
            throw new IllegalStateException(e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    @Override
    public void storeKey(KeyCoordinates keyCoordinates, KeyPair keyPair) {
        lock.lock();
        try {
            storeKey(current(keyCoordinates), keyPair);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void storeNextKey(KeyCoordinates keyCoordinates, KeyPair keyPair) {
        lock.lock();
        try {
            storeKey(next(keyCoordinates), keyPair);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<InteractionEvent> getInteractions(Identifier identifier) {
        return held(interactions(identifier)).map(
        c -> c.getEventsList().stream().map(e -> (InteractionEvent) ProtobufEventFactory.from(e)).toList()).orElse(
        List.of());
    }

    @Override
    public synchronized void removeInteraction(InteractionEvent interaction) {
        var others = getInteractions(interaction.getIdentifier()).stream()
                                                                 .filter(e -> !e.toKeyEvent_()
                                                                                .equals(interaction.toKeyEvent_()))
                                                                 .toList();
        if (others.isEmpty()) {
            removeInteractions(interaction.getIdentifier());
        } else {
            hold(interaction.getIdentifier(), others);
        }
    }

    @Override
    public synchronized void removeInteractions(Identifier identifier) {
        drop(interactions(identifier));
    }

    @Override
    public synchronized void storeInteraction(InteractionEvent interaction) {
        var all = new ArrayList<>(getInteractions(interaction.getIdentifier()));
        all.add(interaction);
        hold(interaction.getIdentifier(), all);
    }

    private void hold(Identifier identifier, List<InteractionEvent> events) {
        hold(interactions(identifier), KeyEventWithAttachmentsContext.newBuilder()
                                                                     .addAllEvents(events.stream()
                                                                                         .map(KeyEvent::toKeyEvent_)
                                                                                         .toList())
                                                                     .build());
    }

    @Override
    public Optional<UnconfirmedRotation> getUnconfirmed(Identifier identifier) {
        return held(unconfirmed(identifier)).map(c -> new UnconfirmedRotation(
        (RotationEvent) ProtobufEventFactory.from(c.getEvents(0)),
        c.getAttachmentsList().stream().map(a -> (AttachmentEvent) new AttachmentEventImpl(a)).toList()));
    }

    @Override
    public void removeUnconfirmed(Identifier identifier) {
        drop(unconfirmed(identifier));
    }

    @Override
    public void storeUnconfirmed(UnconfirmedRotation rotation) {
        hold(unconfirmed(rotation.rotation().getIdentifier()), KeyEventWithAttachmentsContext.newBuilder()
                                                                                             .addEvents(
                                                                                             rotation.rotation()
                                                                                                     .toKeyEvent_())
                                                                                             .addAllAttachments(
                                                                                             rotation.attachments()
                                                                                                     .stream()
                                                                                                     .map(
                                                                                                     AttachmentEvent::toEvent_)
                                                                                                     .toList())
                                                                                             .build());
    }

    private Optional<KeyEventWithAttachmentsContext> held(String alias) {
        try {
            var kept = (X509Certificate) keyStore.getCertificate(alias);
            if (kept == null) {
                return Optional.empty();
            }
            var value = ASN1OctetString.getInstance(kept.getExtensionValue(EVENTS.getId())).getOctets();
            return Optional.of(
            KeyEventWithAttachmentsContext.parseFrom(ASN1OctetString.getInstance(value).getOctets()));
        } catch (KeyStoreException | InvalidProtocolBufferException e) {
            // going on without them could make a second event at the same place
            throw new IllegalStateException("Error reading the events of: " + alias, e);
        }
    }

    private void drop(String alias) {
        try {
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias);
            }
        } catch (KeyStoreException e) {
            throw new IllegalStateException("Error deleting the events of: " + alias, e);
        }
    }

    /** Every type of key store holds certificates, so the events are an extension of one that has no other use */
    private void hold(String alias, KeyEventWithAttachmentsContext events) {
        var now = Instant.now();
        var holder = Certificates.selfSign(true, new BcX500NameDnImpl("CN=noop"), BigInteger.ONE,
                                           SignatureAlgorithm.DEFAULT.generateKeyPair(), now,
                                           now.plusSeconds(2_000_000_000), List.of(
            new CertExtension(EVENTS, false, new DEROctetString(events.toByteArray()))));
        try {
            keyStore.setCertificateEntry(alias, holder);
        } catch (KeyStoreException e) {
            throw new IllegalStateException("Error storing the events of: " + alias, e);
        }
    }

    private KeyPair fetch(String alias, KeyCoordinates keyCoordinates) {
        try {
            if (!keyStore.containsAlias(alias)) {
                return null;
            }
        } catch (KeyStoreException e) {
            log.error("Unable to query keystore for: {} : {}", keyCoordinates != null ? keyCoordinates : alias,
                      e.getMessage());
            return null;
        }
        Certificate cert;
        try {
            cert = keyStore.getCertificate(alias);
        } catch (KeyStoreException e) {
            log.error("Unable to retrieve certificate for: {} : {}", keyCoordinates != null ? keyCoordinates : alias,
                      e.getMessage());
            return null;
        }
        var publicKey = cert.getPublicKey();
        PrivateKey privateKey;
        // Clone password so we can safely clear our copy without affecting the provider
        char[] password = passwordProvider.get().clone();
        try {
            privateKey = (PrivateKey) keyStore.getKey(alias, password);
        } catch (UnrecoverableKeyException | KeyStoreException | NoSuchAlgorithmException e) {
            log.error("Unable to retrieve certificate for: {} : {}", keyCoordinates != null ? keyCoordinates : alias,
                      e.getMessage());
            return null;
        } finally {
            Arrays.fill(password, '\0');
        }
        return new KeyPair(publicKey, privateKey);
    }

    private Optional<KeyPair> get(String alias, KeyCoordinates keyCoordinates) {
        return Optional.ofNullable(cached.get(alias, key -> fetch(key, keyCoordinates)));
    }
}
