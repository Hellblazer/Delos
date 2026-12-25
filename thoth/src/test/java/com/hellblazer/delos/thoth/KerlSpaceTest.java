/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachmentAndValidations_;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.thoth.proto.Interval;
import com.hellblazer.delos.thoth.proto.Intervals;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.exception.LiquibaseException;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbcx.JdbcConnectionPool;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.sql.SQLException;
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

    private static void initialize(JdbcConnectionPool connectionPoolA, JdbcConnectionPool connectionPoolB)
    throws SQLException {
        var database = new H2Database();
        try (var connection = connectionPoolA.getConnection()) {
            database.setConnection(new liquibase.database.jvm.JdbcConnection(connection));
            try (Liquibase liquibase = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(),
                                                     database)) {
                liquibase.update((String) null);
            } catch (LiquibaseException e) {
                throw new IllegalStateException(e);
            }
        }

        database = new H2Database();
        try (var connection = connectionPoolB.getConnection()) {
            database.setConnection(new liquibase.database.jvm.JdbcConnection(connection));
            try (Liquibase liquibase = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(),
                                                     database)) {
                liquibase.update((String) null);
            } catch (LiquibaseException e) {
                throw new IllegalStateException(e);
            }
        }
    }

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

    //    @Test
    public void smokin() throws Exception {
        final var digestAlgorithm = DigestAlgorithm.DEFAULT;
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });

        JdbcConnectionPool connectionPoolA = JdbcConnectionPool.create("jdbc:h2:mem:A;DB_CLOSE_DELAY=-1", "", "");
        connectionPoolA.setMaxConnections(10);
        JdbcConnectionPool connectionPoolB = JdbcConnectionPool.create("jdbc:h2:mem:B;DB_CLOSE_DELAY=-1", "", "");
        connectionPoolB.setMaxConnections(10);

        var spaceA = new KerlSpace(connectionPoolA, DigestAlgorithm.DEFAULT.getOrigin(), DigestAlgorithm.DEFAULT);
        var stereotomyA = new StereotomyImpl(new MemKeyStore(),
                                             new UniKERLDirectPooled(connectionPoolA, digestAlgorithm).create(),
                                             entropy);
        var spaceB = new KerlSpace(connectionPoolB, DigestAlgorithm.DEFAULT.getLast(), DigestAlgorithm.DEFAULT);
        var stereotomyB = new StereotomyImpl(new MemKeyStore(),
                                             new UniKERLDirectPooled(connectionPoolB, digestAlgorithm).create(),
                                             entropy);

        initialize(connectionPoolA, connectionPoolB);

        var identifierA = stereotomyA.newIdentifier();
        try (var connection = connectionPoolA.getConnection()) {
            KerlDHT.updateLocationHash(identifierA.getIdentifier(), digestAlgorithm,
                                       DSL.using(connection, SQLDialect.H2));
        }

        identifierA.rotate();
        var digestA = identifierA.getLastEstablishingEvent().getCoordinates().getDigest();
        var biffA = spaceA.populate(0x1638, new CombinedIntervals(
        new KeyInterval(digestAlgorithm.getOrigin(), digestAlgorithm.getLast())), 0.000125);
        assertNotNull(biffA);
        var bffA = BloomFilter.from(biffA);

        var identifierB = stereotomyB.newIdentifier();
        identifierB.rotate();
        var digestB = identifierB.getLastEstablishingEvent().getCoordinates().getDigest();
        try (var connection = connectionPoolB.getConnection()) {
            KerlDHT.updateLocationHash(identifierB.getIdentifier(), digestAlgorithm,
                                       DSL.using(connection, SQLDialect.H2));
        }
        var biffB = spaceB.populate(0x1638, new CombinedIntervals(
        new KeyInterval(digestAlgorithm.getOrigin(), digestAlgorithm.getLast())), 0.000125);
        assertNotNull(biffB);
        var bffB = BloomFilter.from(biffB);

        assertTrue(bffA.contains(digestA));
        assertFalse(bffA.contains(digestB));

        assertTrue(bffB.contains(digestB));
        assertFalse(bffB.contains(digestA));

        assertNull(
        new UniKERLDirectPooled(connectionPoolA, digestAlgorithm).create().getKeyState(identifierB.getIdentifier()));
        assertNull(
        new UniKERLDirectPooled(connectionPoolB, digestAlgorithm).create().getKeyState(identifierA.getIdentifier()));

        var updateA = spaceA.reconcile(Intervals.newBuilder()
                                                .addIntervals(Interval.newBuilder()
                                                                      .setStart(digestAlgorithm.getOrigin().toDigeste())
                                                                      .setEnd(digestAlgorithm.getLast().toDigeste())
                                                                      .build())
                                                .setHave(biffB)
                                                .build(),
                                       new UniKERLDirectPooled(connectionPoolA, digestAlgorithm).create());
        assertNotNull(updateA);
        assertEquals(2, updateA.getEventsCount());

        var updateB = spaceB.reconcile(Intervals.newBuilder()
                                                .addIntervals(Interval.newBuilder()
                                                                      .setStart(digestAlgorithm.getOrigin().toDigeste())
                                                                      .setEnd(digestAlgorithm.getLast().toDigeste())
                                                                      .build())
                                                .setHave(biffA)
                                                .build(),
                                       new UniKERLDirectPooled(connectionPoolB, digestAlgorithm).create());
        assertNotNull(updateB);
        assertEquals(2, updateB.getEventsCount());

        spaceA.update(updateB.getEventsList(), new UniKERLDirectPooled(connectionPoolA, digestAlgorithm).create());
        spaceB.update(updateA.getEventsList(), new UniKERLDirectPooled(connectionPoolB, digestAlgorithm).create());

        assertNotNull(
        new UniKERLDirectPooled(connectionPoolA, digestAlgorithm).create().getKeyState(identifierB.getIdentifier()));
        assertNotNull(
        new UniKERLDirectPooled(connectionPoolB, digestAlgorithm).create().getKeyState(identifierA.getIdentifier()));
    }
}
