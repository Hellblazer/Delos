/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachmentAndValidations_;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class KerlSpaceTest {

    /**
     * A fork offered by a peer is dropped, and the rest of the peer's events are still applied
     */
    @Test
    public void forkedEventDoesNotBlockTheBatch() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var pool = JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), "", "");
        try (var connection = pool.getConnection()) {
            var database = new H2Database();
            database.setConnection(new liquibase.database.jvm.JdbcConnection(connection));
            try (var liquibase = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(), database)) {
                liquibase.update((String) null);
            }
        }
        var keyStore = new MemKeyStore();
        var peer = new MemKERL(DigestAlgorithm.DEFAULT);
        var forked = new StereotomyImpl(keyStore, peer, entropy).newIdentifier();
        var other = new StereotomyImpl(keyStore, peer, entropy).newIdentifier();

        try (var kerl = new UniKERLDirectPooled(pool, DigestAlgorithm.DEFAULT).create()) {
            kerl.append(peer.getKeyEvent(forked.getLastEstablishmentEvent()));
            kerl.append(peer.getKeyEvent(other.getLastEstablishmentEvent()));
            // the peer extends both identifiers from their inception, while one is rotated here
            forked.seal(InteractionSpecification.newBuilder());
            other.seal(InteractionSpecification.newBuilder());
            new StereotomyImpl(keyStore, kerl, entropy).controlOf(forked.getIdentifier()).rotate();
            var rotated = kerl.getKeyState(forked.getIdentifier());

            var updates = Stream.of(forked, other)
                                .map(i -> KeyEventWithAttachmentAndValidations_.newBuilder()
                                                                               .setEvent(
                                                                               peer.getKeyEvent(i.getCoordinates())
                                                                                   .toKeyEvent_())
                                                                               .build())
                                .toList();
            new KerlSpace(pool, DigestAlgorithm.DEFAULT.getOrigin(), DigestAlgorithm.DEFAULT).update(updates,
                                                                                                        new CachingKERL(
                                                                                                        f -> f.apply(
                                                                                                        kerl)));

            assertEquals(rotated, kerl.getKeyState(forked.getIdentifier()));
            assertEquals(other.getCoordinates(), kerl.getKeyState(other.getIdentifier()).getCoordinates());
        } finally {
            pool.dispose();
        }
    }

    /** Predecessors send the same new identifiers at the same time, each in an order of its own */
    @Test
    public void updatesOfTheSameIdentifiersDoNotFailEachOther() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var pool = JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), "", "");
        try (var connection = pool.getConnection()) {
            var database = new H2Database();
            database.setConnection(new liquibase.database.jvm.JdbcConnection(connection));
            try (var liquibase = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(), database)) {
                liquibase.update((String) null);
            }
        }
        var peer = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), peer, entropy);
        var space = new KerlSpace(pool, DigestAlgorithm.DEFAULT.getOrigin(), DigestAlgorithm.DEFAULT);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int trial = 0; trial < 20; trial++) {
                var identifiers = Stream.generate(stereotomy::newIdentifier).limit(8).toList();
                var events = identifiers.stream()
                                        .map(i -> KeyEventWithAttachmentAndValidations_.newBuilder()
                                                                                       .setEvent(peer.getKeyEvent(
                                                                                       i.getCoordinates()).toKeyEvent_())
                                                                                       .build())
                                        .toList();
                var log = new MemKERL(DigestAlgorithm.DEFAULT);
                var barrier = new CyclicBarrier(2);
                var updates = Stream.of(events, events.reversed()).map(batch -> executor.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    space.update(batch, log);
                    return null;
                })).toList();
                for (var update : updates) {
                    update.get(60, TimeUnit.SECONDS);
                }
                identifiers.forEach(i -> assertNotNull(log.getKeyState(i.getIdentifier())));
            }
        } finally {
            pool.dispose();
        }
    }
}
