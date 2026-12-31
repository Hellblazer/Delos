/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.delphinius.Oracle;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.state.SqlStateMachine;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import deterministic.org.h2.jdbc.JdbcConnection;
import org.h2.jdbcx.JdbcConnectionPool;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.MVStoreException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * What a domain holds is released when it is stopped, and it answers before it has a block. One domain, no cluster:
 * nothing here waits on gossip
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class DomainStopTest {

    private File            blocks;
    private ExecutorService executor;
    private Router          router;
    private ProcessDomain   domain;
    private Duration        patience = Domain.STOP_PATIENCE;

    @TempDir
    private Path directory;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var context = new DynamicContextImpl<Member>(DigestAlgorithm.DEFAULT.getLast(), 5, 0.2, 3);
        router = new LocalServer(UUID.randomUUID().toString(), member).router(
        ServerConnectionCache.newBuilder().setTarget(30), executor);
        var pdParams = new ProcessDomain.ProcessDomainParameters(
        "jdbc:h2:mem:sql-%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), Duration.ofSeconds(5),
        "jdbc:h2:" + directory.resolve("dht"),
        Path.of("target", "stop-chkpoints-" + Entropy.nextBitsStreamLong()), Duration.ofMillis(10), 0.00125,
        Duration.ofSeconds(5), 3, Duration.ofMillis(100), 10, 0.1,
        "jdbc:h2:" + directory.resolve("keys"));
        blocks = Files.createTempDirectory("stop").resolve("blocks").toFile();
        var choam = Parameters.newBuilder()
                              .setMvBuilder(new Parameters.MvStoreBuilder().setFileName(blocks));
        var runtime = RuntimeParameters.newBuilder()
                                       .setFoundation(FoundationSeal.getDefaultInstance())
                                       .setContext(context)
                                       .setCommunications(router);
        domain = new ProcessDomain(DigestAlgorithm.DEFAULT.getOrigin(), member, pdParams, choam, runtime,
                                   EndpointProvider.allocatePort(),
                                   com.hellblazer.delos.fireflies.Parameters.newBuilder(), null) {
            @Override
            Duration stopPatience() {
                return patience;
            }
        };
        router.start();
    }

    @AfterEach
    public void after() {
        if (router != null) {
            router.close(Duration.ofSeconds(0));
        }
        executor.shutdown();
    }

    @Test
    public void choamTimeoutKeepsSqlOpenForRetry() throws Exception {
        var connection = stateConnection();
        var release = new CompletableFuture<Void>();
        var worker = Threads.start(domain.choam.getScheduler(), release::join);
        try {
            patience = Duration.ZERO;
            assertThrows(Domain.IncompleteShutdownException.class, domain::stop);
            assertFalse(connection.isClosed());
            assertThrows(MVStoreException.class, () -> MVStore.open(blocks.getPath()));
            assertThrows(IllegalStateException.class, domain::start);
        } finally {
            release.complete(null);
            worker.join();
            patience = Domain.STOP_PATIENCE;
            domain.stop();
        }
        assertTrue(connection.isClosed());
        MVStore.open(blocks.getPath()).close();
    }

    @Test
    public void interruptedChoamWaitKeepsSqlOpenForRetry() throws Exception {
        var connection = stateConnection();
        var release = new CompletableFuture<Void>();
        var worker = Threads.start(domain.choam.getScheduler(), release::join);
        try {
            Thread.currentThread().interrupt();
            var failure = assertThrows(Domain.IncompleteShutdownException.class, domain::stop);
            assertTrue(Thread.interrupted());
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertFalse(connection.isClosed());
        } finally {
            Thread.interrupted();
            release.complete(null);
            worker.join();
            domain.stop();
        }
        assertTrue(connection.isClosed());
    }

    @Test
    public void viewTimeoutKeepsBothPoolsOpenForRetry() throws Exception {
        domain.startServices();
        var pool = (JdbcConnectionPool) get(ProcessDomain.class, "connectionPool");
        var keys = (JdbcConnectionPool) get(ProcessDomain.class, "keysPool");
        var release = new CompletableFuture<Void>();
        var worker = viewThreads().start(release::join);
        try {
            patience = Duration.ZERO;
            assertThrows(Domain.IncompleteShutdownException.class, domain::stop);
            assertTrue(stateConnection().isClosed(), "CHOAM should have finished");
            pool.getConnection().close();
            keys.getConnection().close();

            // Only the view is left to wait for. Interrupt a retry before releasing its worker.
            patience = Domain.STOP_PATIENCE;
            Thread.currentThread().interrupt();
            var failure = assertThrows(Domain.IncompleteShutdownException.class, domain::stop);
            assertTrue(Thread.interrupted());
            assertInstanceOf(InterruptedException.class, failure.getCause());
            pool.getConnection().close();
            keys.getConnection().close();
        } finally {
            Thread.interrupted();
            release.complete(null);
            worker.join();
            patience = Domain.STOP_PATIENCE;
            domain.stop();
        }
        assertThrows(IllegalStateException.class, () -> pool.getConnection().close());
        assertThrows(IllegalStateException.class, () -> keys.getConnection().close());
    }

    private Threads viewThreads() throws Exception {
        Field field = com.hellblazer.delos.fireflies.View.class.getDeclaredField("threads");
        field.setAccessible(true);
        return (Threads) field.get(domain.getFoundation());
    }

    @Test
    public void stopClosesTheSqlState() throws Exception {
        var connection = stateConnection();
        assertFalse(connection.isClosed());


        domain.stop();

        assertTrue(connection.isClosed(), "the SQL state is still open");
        domain.stop(); // and stopping again is harmless
    }

    /** After a loss of power the files open whole, and the one that says who is who has all that was committed */
    @Test
    public void theDatabasesHaveWholeFiles() throws Exception {
        var files = directory.toRealPath(); // H2 names the file without links, and on macOS /var is one
        assertEquals("chunks:" + files.resolve("dht"), file("connectionPool"));
        assertEquals("synced:" + files.resolve("keys"), file("keysPool"));
        domain.stop();
    }

    private String file(String pool) throws Exception {
        try (var connection = ((JdbcConnectionPool) get(ProcessDomain.class, pool)).getConnection();
             var rows = connection.createStatement().executeQuery("call database_path()")) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    /** A store that is still open keeps its file locked, also for the process that has it open */
    @Test
    public void stopClosesTheBlockStore() {
        assertThrows(MVStoreException.class, () -> MVStore.open(blocks.getPath()));
        domain.stop();
        MVStore.open(blocks.getPath()).close();
    }

    /** Gossip that is under way when the domain stops still reads the logs of the members */
    @Test
    public void whatTheViewStillDoesHasItsDatabase() throws Exception {
        var pool = (JdbcConnectionPool) get(ProcessDomain.class, "keysPool");
        var stopping = new java.util.concurrent.CountDownLatch(1);
        var read = new java.util.concurrent.CompletableFuture<Boolean>();
        viewThreads().start(() -> {
            try {
                stopping.await();
                Thread.sleep(1_000);
                pool.getConnection().close();
                read.complete(true);
            } catch (Throwable e) {
                read.completeExceptionally(e);
            }
        });
        stopping.countDown();
        domain.stop();
        assertTrue(read.isDone(), "stopped while the view was at work");
        assertTrue(read.get());
    }

    @Test
    public void theRestIsStoppedWhenChoamFailsToStop() throws Exception {
        var connection = stateConnection();
        var choam = mock(CHOAM.class);
        doThrow(new IllegalStateException("choam will not stop")).when(choam).close(any());
        set(Domain.class, "choam", choam);
        var pool = (JdbcConnectionPool) get(ProcessDomain.class, "connectionPool");

        assertThrows(IllegalStateException.class, domain::stop);

        assertThrows(IllegalStateException.class, () -> pool.getConnection().close(),
                     "the DHT connection pool was not disposed");
        assertTrue(connection.isClosed(), "the SQL state is still open");
    }

    @Test
    public void aWriteBeforeTheFirstBlockFails() {
        var namespace = Oracle.namespace("my-org");
        var assertion = namespace.subject("Users", namespace.relation("member"))
                                 .assertion(namespace.object("123", namespace.relation("View")));
        try {
            // the session refuses it for want of a view, as it does any transaction of a domain which is not active
            var failure = assertThrows(IllegalStateException.class, () -> domain.getDelphi().add(assertion));
            assertInstanceOf(InvalidTransaction.class, failure.getCause());
        } finally {
            domain.stop();
        }
    }

    /** The connection that the state machine changes its state with */
    private JdbcConnection stateConnection() throws Exception {
        Field field = SqlStateMachine.class.getDeclaredField("connection");
        field.setAccessible(true);
        return (JdbcConnection) field.get(domain.sqlStateMachine);
    }

    private Object get(Class<?> declaring, String name) throws Exception {
        Field field = declaring.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(domain);
    }

    private void set(Class<?> declaring, String name, Object value) throws Exception {
        Field field = declaring.getDeclaredField(name);
        field.setAccessible(true);
        field.set(domain, value);
    }
}
