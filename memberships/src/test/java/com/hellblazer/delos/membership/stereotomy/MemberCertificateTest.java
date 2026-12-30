/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.membership.stereotomy;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;
import com.hellblazer.delos.cryptography.ssl.Keys;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class MemberCertificateTest {
    private volatile Consumer<Runnable> renewal = Runnable::run;

    private final AtomicBoolean              failing = new AtomicBoolean();
    /** A certificate is only made while it is valid by the clock of the system, so all of this test is in the past */
    private       Instant                    now     = Instant.now().minus(Duration.ofMinutes(150));
    private       ControlledIdentifierMember member;
    private       MemberCertificate          certificate;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyEvent getKeyEvent(EventCoordinates coordinates) {
                if (failing.get()) {
                    throw new IllegalStateException("not available");
                }
                return super.getKeyEvent(coordinates);
            }
        };
        member = new ControlledIdentifierMember(new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier());
        var clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Instant instant() {
                return now;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };
        certificate = new MemberCertificate(member, Duration.ofHours(3), SignatureAlgorithm.DEFAULT, clock,
                                            task -> renewal.accept(task));
    }

    @Test
    public void itChangesWithTheKeysAndBeforeItsTimeIsOver() {
        var first = certificate.get();
        now = now.plus(Duration.ofMinutes(119));
        assertSame(first, certificate.get());
        now = now.plus(Duration.ofMinutes(1));
        var renewed = certificate.get();
        assertNotSame(first, renewed);
        assertTrue(renewed.getX509Certificate().getNotAfter().after(first.getX509Certificate().getNotAfter()));

        member.getIdentifier().rotate();
        var rotated = certificate.get();
        assertNotSame(renewed, rotated);
        assertSame(rotated, certificate.get());
    }

    /** A member that nobody has asked for long. With the real time, as no certificate is made outside its own */
    @Test
    public void oneWhoseTimeIsOverIsNotGivenOut() throws Exception {
        var brief = new MemberCertificate(member, Duration.ofSeconds(3), SignatureAlgorithm.DEFAULT, Clock.systemUTC(),
                                          _ -> fail("in the background"));
        var first = brief.get().getX509Certificate();
        while (!Instant.now().isAfter(first.getNotAfter().toInstant())) {
            Thread.sleep(50);
        }
        var next = brief.get().getX509Certificate();
        assertNotSame(first, next);
        assertTrue(next.getNotAfter().after(first.getNotAfter()));
    }

    /** Handshakes ask, on the threads that serve all connections */
    @Test
    public void nobodyWaitsForTheNextOne() {
        var tasks = new ArrayList<Runnable>();
        renewal = tasks::add;
        var first = certificate.get();
        assertTrue(tasks.isEmpty());
        member.getIdentifier().rotate();
        assertSame(first, certificate.get());
        assertSame(first, certificate.get());
        assertEquals(1, tasks.size(), "made more than once");
        tasks.getFirst().run();
        var second = certificate.get();
        assertNotSame(first, second);

        member.getIdentifier().rotate();
        renewal = _ -> {
            throw new RejectedExecutionException();
        };
        assertSame(second, certificate.get());
        renewal = Runnable::run;
        assertNotSame(second, certificate.get());
    }

    @Test
    public void theOneBeforeIsUsedWhileThereCanBeNoOther() {
        failing.set(true);
        assertThrows(IllegalStateException.class, certificate::get);
        failing.set(false);
        var first = certificate.get();
        member.getIdentifier().rotate();
        failing.set(true);
        assertSame(first, certificate.get());
        failing.set(false);
        assertSame(first, certificate.get(), "asked again at once");
        now = now.plus(Duration.ofSeconds(1));
        assertNotSame(first, certificate.get());
    }

    /** The certificate changes between the questions of a handshake */
    @Test
    public void aHandshakeHasTheKeyOfItsCertificate() {
        var keys = new Keys("node", certificate);
        var first = certificate.get();
        var alias = keys.chooseEngineServerAlias(null, null, null);
        assertEquals("node", alias);
        member.getIdentifier().rotate();
        var second = certificate.get();
        var next = keys.chooseEngineClientAlias(null, null, null);
        assertNotEquals(alias, next);
        assertPair(first, keys, alias);
        assertPair(second, keys, next);
        assertEquals(next, keys.chooseEngineServerAlias(null, null, null));

        member.getIdentifier().rotate();
        keys.chooseEngineServerAlias(null, null, null);
        assertPair(second, keys, next);
        assertNull(keys.getPrivateKey(alias));
        assertNull(keys.getCertificateChain(alias));
    }

    private static void assertPair(CertificateWithPrivateKey expected, Keys keys, String alias) {
        assertSame(expected.getPrivateKey(), keys.getPrivateKey(alias));
        assertSame(expected.getX509Certificate(), keys.getCertificateChain(alias)[0]);
    }
}
