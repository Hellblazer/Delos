/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.membership.stereotomy;

import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The certificate of a member, signed with its current keys. There is another one as soon as the member has rotated its
 * keys, or most of its time is over.
 *
 * @author hal.hildebrand
 */
public class MemberCertificate implements Supplier<CertificateWithPrivateKey> {
    private static final Logger   log   = LoggerFactory.getLogger(MemberCertificate.class);
    /** After an attempt that failed. The certificate before is given out until then */
    private static final Duration RETRY = Duration.ofSeconds(1);

    private final    SignatureAlgorithm         algorithm;
    private final    Clock                      clock;
    private final    ReentrantLock              lock = new ReentrantLock();
    private final    ControlledIdentifierMember member;
    private final    Duration                   valid;
    private volatile Provisioned                current;
    private volatile Instant                    retry = Instant.MIN;

    public MemberCertificate(ControlledIdentifierMember member, Duration valid) {
        this(member, valid, SignatureAlgorithm.DEFAULT, Clock.systemUTC());
    }

    public MemberCertificate(ControlledIdentifierMember member, Duration valid, SignatureAlgorithm algorithm,
                             Clock clock) {
        this.member = member;
        this.valid = valid;
        this.algorithm = algorithm;
        this.clock = clock;
    }

    @Override
    public CertificateWithPrivateKey get() {
        var held = current;
        if (held != null) {
            // Many ask, and to make one may take reads of the log
            if (held.isCurrent() || clock.instant().isBefore(retry) || !lock.tryLock()) {
                return held.certificate;
            }
        } else {
            lock.lock();
        }
        try {
            held = current;
            if (held != null && held.isCurrent()) {
                return held.certificate;
            }
            try {
                // read before, so that a rotation meanwhile leads to another one
                var keys = member.getIdentifier().getLastEstablishmentEvent();
                var now = clock.instant();
                var next = new Provisioned(member.getCertificateWithPrivateKey(now, valid, algorithm), keys,
                                           now.plus(valid.multipliedBy(2).dividedBy(3)));
                current = next;
                log.info("New certificate of: {} for the keys of: {}", member.getId(), keys);
                return next.certificate;
            } catch (RuntimeException e) {
                if (held == null) {
                    throw e;
                }
                log.warn("No new certificate of: {}, using the one before", member.getId(), e);
                retry = clock.instant().plus(RETRY);
                return held.certificate;
            }
        } finally {
            lock.unlock();
        }
    }

    private class Provisioned {
        private final CertificateWithPrivateKey certificate;
        private final EventCoordinates          keys;
        private final Instant                   renewal;

        private Provisioned(CertificateWithPrivateKey certificate, EventCoordinates keys, Instant renewal) {
            this.certificate = certificate;
            this.keys = keys;
            this.renewal = renewal;
        }

        private boolean isCurrent() {
            return keys.equals(member.getIdentifier().getLastEstablishmentEvent()) && clock.instant().isBefore(renewal);
        }
    }
}
