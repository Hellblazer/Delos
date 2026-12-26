/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.FirstSight.Verdict;
import com.hellblazer.delos.stereotomy.KERL.EventWithAttachments;
import com.hellblazer.delos.stereotomy.KnownKeys;
import com.hellblazer.delos.stereotomy.LogsUnavailableException;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers.Standing;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.h2.api.Trigger;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The copy of the key event logs that a node goes by, while its database does not answer
 *
 * @author hal.hildebrand
 */
public class PooledLogsTest {

    private JdbcConnectionPool       pool;
    private SelfAddressingIdentifier id;
    private KERL_                    log;
    private EstablishmentEvent       inception;
    private EstablishmentSeal        keys;

    @AfterEach
    public void after() {
        pool.dispose();
    }

    @BeforeEach
    public void before() throws Exception {
        pool = JdbcConnectionPool.create("jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), "", "");
        pool.setMaxConnections(1);
        pool.setLoginTimeout(1);
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 5, 5, 5 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var controlled = new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
        id = controlled.getIdentifier();
        inception = controlled.getLastEstablishingEvent();
        controlled.rotate();
        keys = EstablishmentSeal.of(controlled.getLastEstablishingEvent(), DigestAlgorithm.DEFAULT);
        log = KERL_.newBuilder()
                   .addAllEvents(kerl.kerl(id).stream().map(EventWithAttachments::toKeyEvente).toList())
                   .build();
    }

    @Test
    public void whatCannotBeStoredIsNotDropped() throws Exception {
        var logs = PooledLogs.open(pool, DigestAlgorithm.DEFAULT);
        var known = new KnownKeys(logs, (_, _) -> Verdict.TAKE);
        assertEquals(Verdict.TAKE, known.meet(id, log, _ -> true));
        try (var _ = pool.getConnection()) {
            assertThrows(LogsUnavailableException.class, () -> known.keep(List.of(id)));
            assertEquals(Standing.CURRENT, known.standing(id, keys));
        }
        known.keep(List.of(id));
        assertEquals(Standing.CURRENT, new KnownKeys(logs).standing(id, keys));
    }

    /** The first event goes in, and the rotation after it does not */
    @Test
    public void whatIsStoredInPartIsNotDropped() throws Exception {
        var logs = PooledLogs.open(pool, DigestAlgorithm.DEFAULT);
        var known = new KnownKeys(logs, (_, _) -> Verdict.TAKE);
        assertEquals(Verdict.TAKE, known.meet(id, log, _ -> true));
        FailsAfterOne.inserts.set(0);
        execute("create trigger fails before insert on stereotomy.event for each row call '%s'".formatted(
        FailsAfterOne.class.getName()));
        assertThrows(LogsUnavailableException.class, () -> known.keep(List.of(id)));
        assertEquals(Standing.CURRENT, known.standing(id, keys));
        assertNull(logs.getKeyState(id), "or the replaced keys would be the current ones after a restart");

        execute("drop trigger stereotomy.fails");
        known.keep(List.of(id));
        assertEquals(Standing.CURRENT, new KnownKeys(logs).standing(id, keys));
    }

    private void execute(String sql) throws SQLException {
        try (var connection = pool.getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    public static class FailsAfterOne implements Trigger {
        private static final AtomicInteger inserts = new AtomicInteger();

        @Override
        public void fire(Connection connection, Object[] before, Object[] after) throws SQLException {
            if (inserts.incrementAndGet() > 1) {
                throw new SQLException("the disk is full");
            }
        }
    }

    @Test
    public void oneThatCannotBeReadIsNoStranger() throws Exception {
        var logs = PooledLogs.open(pool, DigestAlgorithm.DEFAULT);
        var before = new KnownKeys(logs, (_, _) -> Verdict.TAKE);
        before.meet(id, log, _ -> true);
        before.keep(List.of(id));

        var known = new KnownKeys(logs, (_, _) -> Verdict.TAKE); // as after a restart
        try (var _ = pool.getConnection()) {
            assertEquals(Verdict.RETRY, known.meet(id, log, _ -> true));
            assertEquals(Verdict.RETRY, known.meet(id, _ -> log, _ -> true));
            assertTrue(known.verifierFor(id).isEmpty());
            // replaced keys, that would do for one that is not known
            assertTrue(known.verifierFor(id, List.of(inception)).isEmpty());
            assertFalse(known.learn(id, log));
            assertEquals(Standing.UNKNOWN, known.standing(id, keys));
        }
        assertEquals(Standing.CURRENT, known.standing(id, keys));
        assertTrue(known.verifierFor(id).isPresent());
    }
}
