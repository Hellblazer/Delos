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
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The certificate of a member, signed with its current keys. Another one is made once the member has rotated its keys,
 * or most of its time is over.
 *
 * @author hal.hildebrand
 */
public class MemberCertificate implements Supplier<CertificateWithPrivateKey> {
    private static final Logger   log   = LoggerFactory.getLogger(MemberCertificate.class);
    /** After an attempt that failed. The certificate before is given out until then */
    private static final Duration RETRY = Duration.ofSeconds(1);

    private final    SignatureAlgorithm         algorithm;
    private final    Clock                      clock;
    private final    ControlledIdentifierMember member;
    private final    Executor                   renewal;
    private final    AtomicBoolean              renewing = new AtomicBoolean();
    private final    Duration                   valid;
    private volatile Provisioned                current;
    private volatile Instant                    retry = Instant.MIN;

    public MemberCertificate(ControlledIdentifierMember member, Duration valid) {
        this(member, valid, SignatureAlgorithm.DEFAULT, Clock.systemUTC(), Thread::startVirtualThread);
    }

    /** @param renewal - makes the certificates after the first one */
    public MemberCertificate(ControlledIdentifierMember member, Duration valid, SignatureAlgorithm algorithm,
                             Clock clock, Executor renewal) {
        this.member = member;
        this.valid = valid;
        this.algorithm = algorithm;
        this.clock = clock;
        this.renewal = renewal;
    }

    /**
     * Only the first call makes a certificate itself. This is asked in handshakes, and to make one may take reads of the
     * log and wait for a rotation. So the one before is given out until there is another, unless its time is over: others
     * would refuse it.
     */
    @Override
    public CertificateWithPrivateKey get() {
        var held = current;
        if (held == null) {
            return first();
        }
        if (held.isOver() && !clock.instant().isBefore(retry)) {
            return replace(held);
        }
        if (!held.isCurrent() && !clock.instant().isBefore(retry) && renewing.compareAndSet(false, true)) {
            try {
                renewal.execute(this::renew);
            } catch (RuntimeException e) {
                renewing.set(false);
                log.warn("Cannot renew the certificate of: {}", member.getId(), e);
            }
        }
        return current.certificate;
    }

    private synchronized CertificateWithPrivateKey first() {
        if (current == null) {
            current = provision();
        }
        return current.certificate;
    }

    private synchronized CertificateWithPrivateKey replace(Provisioned over) {
        if (current == over && !clock.instant().isBefore(retry)) {
            renewNow();
        }
        return current.certificate;
    }

    private Provisioned provision() {
        // read before, so that a rotation meanwhile leads to another one
        var keys = member.getIdentifier().getLastEstablishmentEvent();
        var now = clock.instant();
        var next = new Provisioned(member.getCertificateWithPrivateKey(now, valid, algorithm), keys,
                                   now.plus(valid.multipliedBy(2).dividedBy(3)));
        log.info("New certificate of: {} for the keys of: {}", member.getId(), keys);
        return next;
    }

    private void renew() {
        try {
            renewNow();
        } finally {
            renewing.set(false);
        }
    }

    private void renewNow() {
        try {
            if (!current.isCurrent()) {
                current = provision();
            }
        } catch (RuntimeException e) {
            log.warn("No new certificate of: {}, using the one before", member.getId(), e);
            retry = clock.instant().plus(RETRY);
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

        private boolean isOver() {
            return clock.instant().isAfter(certificate.getX509Certificate().getNotAfter().toInstant());
        }

        private boolean isCurrent() {
            return keys.equals(member.getIdentifier().getLastEstablishmentEvent()) && clock.instant().isBefore(renewal);
        }
    }
}
