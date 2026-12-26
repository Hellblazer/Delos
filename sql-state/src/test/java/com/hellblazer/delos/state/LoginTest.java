/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import deterministic.org.h2.engine.User;
import deterministic.org.h2.jdbc.JdbcConnection;
import deterministic.org.h2.util.MathUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a state machine logs in to its database
 *
 * @author hal.hildebrand
 */
public class LoginTest {
    @TempDir
    private Path                        directory;
    private final List<SqlStateMachine> opened = new ArrayList<>();

    @AfterEach
    public void after() {
        opened.forEach(SqlStateMachine::close);
        MathUtils.SECURE_RANDOM.remove();
    }

    /** H2 makes the next login of the process wait for a random time, whichever database that is to */
    @Test
    public void aFailedLoginDoesNotKeepOthersFromOpening() throws Exception {
        var url = url();
        open(url, "secret");
        MathUtils.SECURE_RANDOM.set(new SecureRandom()); // the one that fails has its own
        assertThrows(SQLException.class, () -> new JdbcConnection(url, new Properties(), "", "wrong", false).close());
        MathUtils.SECURE_RANDOM.remove();

        open(url(), "");
    }

    /** The salt is random, and part of the script of a checkpoint */
    @Test
    public void theUserIsTheSameOnAllMembers() throws Exception {
        var one = user(open(url(), "secret"));
        assertTrue(one.contains("SALT") && !one.contains("SALT ''"), one);
        assertEquals(one, user(open(url(), "secret")));
    }

    /** The one in the properties was dropped, and the database had none */
    @Test
    public void theDatabaseHasThePasswordItIsGiven() throws Exception {
        var url = url();
        open(url, "secret");
        MathUtils.SECURE_RANDOM.set(new SecureRandom());
        assertThrows(SQLException.class, () -> new JdbcConnection(url, new Properties(), "", "", false).close());
        MathUtils.SECURE_RANDOM.set(new SecureRandom());
        new JdbcConnection(url, new Properties(), "", "secret", false).close();
    }

    /** Else whoever has the checkpoint of one group can prepare for the passwords of all */
    @Test
    public void anotherGroupHasAnotherSalt() throws Exception {
        var one = DigestAlgorithm.DEFAULT.digest("one");
        var user = user(open(one, url(), "secret"));
        assertEquals(user, user(open(one, url(), "secret")));
        assertNotEquals(user, user(open(DigestAlgorithm.DEFAULT.digest("another"), url(), "secret")));
    }

    private static String user(SqlStateMachine machine) {
        var users = machine.getSession().getDatabase().getAllUsersAndRoles().stream().filter(User.class::isInstance).toList();
        assertEquals(1, users.size());
        return users.getFirst().getCreateSQL();
    }

    private static String url() {
        return "jdbc:h2:mem:login-" + UUID.randomUUID();
    }

    private SqlStateMachine open(String url, String password) {
        return open(DigestAlgorithm.DEFAULT.getOrigin(), url, password);
    }

    private SqlStateMachine open(Digest group, String url, String password) {
        var info = new Properties();
        info.setProperty("PASSWORD", password);
        var machine = new SqlStateMachine(DigestAlgorithm.DEFAULT.getLast(), group, url, info, directory.toFile());
        opened.add(machine);
        return machine;
    }
}
