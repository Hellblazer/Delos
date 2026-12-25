/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import liquibase.Liquibase;
import liquibase.database.core.H2Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.hellblazer.delos.utils.Utils.b64;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What one member sends another so that both hold the same key logs */
public class KerlSpaceReconcileTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private final List<Node> nodes = new ArrayList<>();
    private       SecureRandom entropy;

    @BeforeEach
    public void before() throws Exception {
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
    }

    @AfterEach
    public void after() {
        nodes.forEach(n -> n.pool.dispose());
        nodes.clear();
    }

    /** The filter of what a member holds is sized by its events, not by the identifiers they belong to */
    @Test
    public void aLongLogDoesNotBlindTheFilter() throws Exception {
        var node = node();
        node.hold(log(800));

        BloomFilter<Digest> have = BloomFilter.from(node.have(42, 0.00125));
        var claimed = 0;
        for (int i = 0; i < 2000; i++) {
            if (have.contains(ALGORITHM.digest("an event it lacks " + i))) {
                claimed++;
            }
        }
        assertTrue(claimed < 40, "claims to have %s of 2000 events that it lacks".formatted(claimed));
    }

    /** One identifier's log: its inception and the interactions after it */
    private List<KeyEvent> log(int length) {
        var source = new MemKERL(ALGORITHM);
        var identifier = new StereotomyImpl(new MemKeyStore(), source, entropy).newIdentifier();
        var events = new ArrayList<KeyEvent>();
        events.add(source.getKeyEvent(identifier.getCoordinates()));
        for (int i = 1; i < length; i++) {
            identifier.seal(InteractionSpecification.newBuilder());
            events.add(source.getKeyEvent(identifier.getCoordinates()));
        }
        return events;
    }

    private Node node() throws Exception {
        var node = new Node();
        nodes.add(node);
        return node;
    }

    private static class Node {
        private final JdbcConnectionPool pool;
        private final CachingKERL        kerl;
        private final KerlSpace          space;

        private Node() throws Exception {
            pool = JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), "", "");
            try (var connection = pool.getConnection()) {
                var database = new H2Database();
                database.setConnection(new JdbcConnection(connection));
                try (var liquibase = new Liquibase("/initialize-thoth.xml", new ClassLoaderResourceAccessor(),
                                                   database)) {
                    liquibase.update((String) null);
                }
            }
            var direct = new UniKERLDirectPooled(pool, ALGORITHM);
            kerl = new CachingKERL(f -> {
                try (var k = direct.create()) {
                    return f.apply(k);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            space = new KerlSpace(pool, ALGORITHM.getOrigin(), ALGORITHM);
        }

        private Biff have(long seed, double fpr) throws Exception {
            locate();
            return space.populate(seed, everywhere(), fpr);
        }

        private void hold(List<KeyEvent> events) {
            events.forEach(kerl::append);
        }

        private CombinedIntervals everywhere() {
            return new CombinedIntervals(new KeyInterval(ALGORITHM.getOrigin(), ALGORITHM.getLast()));
        }

        /** Place every identifier where the interval from the origin to the end of the ring finds it */
        private void locate() throws Exception {
            try (var connection = pool.getConnection(); var statement = connection.prepareStatement(
            "insert into thoth.identifier_location_hash select id, cast(? as varchar) from stereotomy.identifier "
            + "where id > 0 and id not in (select identifier from thoth.identifier_location_hash)")) {
                statement.setString(1, b64(ALGORITHM.getOrigin().getBytes()));
                statement.execute();
            }
        }
    }
}
