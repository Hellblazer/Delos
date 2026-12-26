/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.stereotomy;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hellblazer.delos.cryptography.ssl.CertificateValidator;
import com.hellblazer.delos.stereotomy.Stereotomy.Decoded;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import static com.hellblazer.delos.stereotomy.identifier.QualifiedBase64Identifier.qb64;

/**
 * @author hal.hildebrand
 */
public class StereotomyValidator implements CertificateValidator {
    private static final Logger log = LoggerFactory.getLogger(StereotomyValidator.class);


    /** By the certificate itself, which a session returns each time. With the keys that were known when it was last checked */
    private final Cache<X509Certificate, Checked> checked = Caffeine.newBuilder().weakKeys().build();
    private final Verifiers                        verifiers;

    public StereotomyValidator(Verifiers verifiers) {
        this.verifiers = verifiers;
    }

    public void validate(final X509Certificate cert) throws CertificateException {
        var publicKey = cert.getPublicKey();
        var basicId = new BasicIdentifier(publicKey);

        var decoded = Stereotomy.decode(cert);
        if (decoded.isEmpty()) {
            throw new CertificateException();
        }
        final var qb64Id = qb64(basicId);
        Decoded decoder = decoded.get();
        var verifier = verifiers.verifierFor(decoded.get().identifier(), ShownKeys.in(cert));
        if (verifier.isEmpty()) {
            throw new CertificateException(String.format("No verifier for identifier: %s", decoded.get().identifier()));
        }
        if (!verifier.get().verify(decoder.signature(), qb64Id)) {
            throw new CertificateException(String.format("Cannot verify cert public key signature for %s", basicId));
        }
    }

    /**
     * A key that was replaced stops to count as soon as the rotation is known here, for the connections made with it too
     */
    @Override
    public void validateAgain(X509Certificate cert) throws CertificateException {
        var last = checked.getIfPresent(cert);
        var identifier = last != null ? last.identifier : Stereotomy.decode(cert)
                                                                    .map(Decoded::identifier)
                                                                    .orElseThrow(CertificateException::new);
        var current = verifiers.establishment(identifier).orElse(null);
        if (current == null) {
            if (last == null) {
                checked.put(cert, new Checked(identifier, null, null));
            }
            return; // nothing says that the keys were replaced
        }
        if (last == null || !current.equals(last.keys)) {
            last = check(cert, identifier, current);
            checked.put(cert, last);
        }
        if (last.refused != null) {
            throw new CertificateException(last.refused);
        }
    }

    private Checked check(X509Certificate cert, Identifier identifier, EstablishmentSeal keys) {
        try {
            validate(cert);
            return new Checked(identifier, keys, null);
        } catch (CertificateException e) {
            log.info("The keys of: {} were replaced since it connected: {}", identifier, e.getMessage());
            return new Checked(identifier, keys, String.valueOf(e.getMessage()));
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
    private record Checked(Identifier identifier, EstablishmentSeal keys, String refused) {
    }
}
