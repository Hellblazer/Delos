/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.ssl.CertificateValidator;
import com.hellblazer.delos.cryptography.ssl.ReplacedException;
import com.hellblazer.delos.cryptography.ssl.UnprovenException;
import com.hellblazer.delos.stereotomy.Stereotomy.Decoded;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.cert.CertificateException;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static com.hellblazer.delos.stereotomy.identifier.QualifiedBase64Identifier.qb64;

/**
 * @author hal.hildebrand
 */
public class StereotomyValidator implements CertificateValidator {
    /** By how much the clocks of two members may differ. A certificate counts as valid for so long before and after its time */
    public static final  Duration CLOCK_SKEW = Duration.ofMinutes(5);
    private static final Logger   log        = LoggerFactory.getLogger(StereotomyValidator.class);

    /** By the certificate itself, which a session returns each time. With the keys that were known when it was last checked */
    private final Cache<X509Certificate, Checked> checked = Caffeine.newBuilder().weakKeys().build();
    private final Clock                            clock;
    private final Verifiers                        verifiers;

    public StereotomyValidator(Verifiers verifiers) {
        this(verifiers, Clock.systemUTC());
    }

    public StereotomyValidator(Verifiers verifiers, Clock clock) {
        this.verifiers = verifiers;
        this.clock = clock;
    }

    public void validate(final X509Certificate cert) throws CertificateException {
        checkTime(cert);
        var publicKey = cert.getPublicKey();
        var basicId = new BasicIdentifier(publicKey);

        var decoded = Stereotomy.decode(cert);
        if (decoded.isEmpty()) {
            throw new CertificateException();
        }
        final var qb64Id = qb64(basicId);
        Decoded decoder = decoded.get();
        var shown = ShownKeys.in(cert);
        var verifier = verifiers.verifierFor(decoded.get().identifier(), shown);
        if (verifier.isPresent() && verifier.get().verify(decoder.signature(), qb64Id)) {
            return;
        }
        if (verifiers.unproven(decoder.identifier(), shown).filter(v -> v.verify(decoder.signature(), qb64Id)).isPresent()) {
            throw new UnprovenException("The events before those shown are not known: " + decoder.identifier());
        }
        if (verifier.isEmpty()) {
            throw new CertificateException(String.format("No verifier for identifier: %s", decoded.get().identifier()));
        }
        var message = String.format("Cannot verify cert public key signature for %s", basicId);
        if (isReplaced(decoder, shown, qb64Id)) {
            throw new ReplacedException(message);
        }
        throw new CertificateException(message);
    }

    /**
     * The last event shown signed the certificate, and a later one is known. Whether that event was ever in the log is
     * not known, so this is no reason to trust it
     */
    private boolean isReplaced(Decoded decoded, List<EstablishmentEvent> shown, String signed) {
        if (shown.isEmpty()) {
            return false;
        }
        var last = shown.getLast();
        return last.getIdentifier().equals(decoded.identifier())
        && verifiers.establishment(decoded.identifier())
                    .filter(known -> Long.compareUnsigned(known.sequenceNumber(),
                                                          last.getSequenceNumber().longValue()) > 0)
                    .isPresent()
        && new Verifier.DefaultVerifier(last.getKeys()).verify(decoded.signature(), signed);
    }

    /**
     * A key that was replaced stops to count as soon as the rotation is known here, for the connections made with it too.
     * So does a certificate whose time is over
     */
    @Override
    public void validateAgain(X509Certificate cert) throws CertificateException {
        checkTime(cert);
        var last = checked.getIfPresent(cert);
        var identifier = last != null ? last.identifier : Stereotomy.decode(cert)
                                                                    .map(Decoded::identifier)
                                                                    .orElseThrow(CertificateException::new);
        var current = verifiers.establishment(identifier).orElse(null);
        if (current == null) {
            if (last == null) {
                // Nothing says that the keys were replaced. But a server lets some connect whose certificate was
                // refused, and what was known of the identifier then can be gone
                last = verifiers.isLocal() ? check(cert, identifier, null) : new Checked(identifier, null, null);
                checked.put(cert, last);
            }
        } else if (last == null || !current.equals(last.keys)) {
            last = check(cert, identifier, current);
            checked.put(cert, last);
        }
        if (last.refused != null) {
            throw last.refused instanceof UnprovenException ? new UnprovenException(last.refused.getMessage())
                                                            : new CertificateException(last.refused.getMessage());
        }
    }

    private void checkTime(X509Certificate cert) throws CertificateException {
        var now = clock.instant();
        if (now.plus(CLOCK_SKEW).isBefore(cert.getNotBefore().toInstant())) {
            throw new CertificateNotYetValidException("Not valid before: " + cert.getNotBefore().toInstant());
        }
        if (now.minus(CLOCK_SKEW).isAfter(cert.getNotAfter().toInstant())) {
            throw new CertificateExpiredException("Not valid after: " + cert.getNotAfter().toInstant());
        }
    }

    private Checked check(X509Certificate cert, Identifier identifier, EstablishmentSeal keys) {
        try {
            validate(cert);
            return new Checked(identifier, keys, null);
        } catch (CertificateException e) {
            log.info("The connection of: {} does not count: {}", identifier, e.getMessage());
            return new Checked(identifier, keys, e);
        }
    }

    @Override
    public void validateClient(X509Certificate[] chain) throws CertificateException {
        validate(chain[0]);
    }

    @Override
    public void validateServer(X509Certificate[] chain) throws CertificateException {
        validate(chain[0]);
    }

    /** @param refused - why, or null if the certificate counts with these keys */
    private record Checked(Identifier identifier, EstablishmentSeal keys, CertificateException refused) {
    }
}
