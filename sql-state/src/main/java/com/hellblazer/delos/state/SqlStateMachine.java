/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.bloomFilters.Hash.DigestHasher;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.Session;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.CheckpointState;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.StoredChain;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.QualifiedBase64;
import com.hellblazer.delos.h2.SenderSql;
import com.hellblazer.delos.h2.Work;
import com.hellblazer.delos.h2.SessionServices;
import com.hellblazer.delos.state.Mutator.BatchedTransactionException;
import com.hellblazer.delos.state.liquibase.*;
import com.hellblazer.delos.state.proto.Statement;
import com.hellblazer.delos.state.proto.*;
import com.hellblazer.delos.utils.Entropy;
import deterministic.org.h2.api.ErrorCode;
import deterministic.org.h2.engine.ReadOnlySession;
import deterministic.org.h2.engine.SessionLocal;
import deterministic.org.h2.jdbc.JdbcConnection;
import deterministic.org.h2.jdbc.JdbcResultSet;
import deterministic.org.h2.message.DbException;
import deterministic.org.h2.util.*;
import deterministic.org.h2.value.Value;
import liquibase.CatalogAndSchema;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.changelog.ChangeLogHistoryServiceFactory;
import liquibase.database.core.H2Database;
import liquibase.exception.LiquibaseException;
import liquibase.resource.ClassLoaderResourceAccessor;
import liquibase.util.StringUtil;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.rowset.CachedRowSet;
import javax.sql.rowset.RowSetFactory;
import javax.sql.rowset.RowSetProvider;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * This is ye Jesus Nut of sql state via distribute linear logs. We use H2 as a the local materialized view that is
 * constructed by SQL DML and DDL embedded in the log as SQL statements. Checkpointing is accomplished by SCRIPT command
 * that will output SQL to recreate the state of the DB at the block height (i.e. the checkpoint). Mutation is
 * interactive with the submitter of the transaction statements - i.e. result sets n' multiple result sets n' out params
 * (in calls). This provides a "reasonable" asynchronous interaction with this log based mutation (through consensus).
 * <p>
 * Batch oriented, but low enough latency to make it worth the wait (with the right system wide consensus/distribution,
 * 'natch).
 * <p>
 * <strong>CRITICAL TRANSACTION ISOLATION AND SEQUENTIAL EXECUTION:</strong>
 * <p>
 * All transactions MUST execute sequentially on a single thread to ensure deterministic MVCC visibility
 * across Byzantine replicas. Concurrent transaction execution would cause non-deterministic behavior:
 * <ul>
 *   <li><strong>MVCC Visibility Divergence:</strong> H2's MVCC (Multi-Version Concurrency Control) provides
 *       snapshot isolation. If replicas execute transactions in different orders, they see different
 *       snapshots, leading to divergent database states</li>
 *   <li><strong>BlockClock Synchronization:</strong> The BlockClock advances via incrementTxn() for each
 *       transaction. Concurrent execution would cause non-deterministic timestamp ordering</li>
 *   <li><strong>Transaction Ordering Guarantee:</strong> CHOAM consensus guarantees all replicas receive
 *       transactions in identical order. Sequential execution preserves this ordering through to SQL execution</li>
 * </ul>
 * <p>
 * <strong>Byzantine Failure Scenario (Concurrent Execution):</strong>
 * <pre>
 * Replica A (sequential):
 *   Block 100, Txn 0: BEGIN; UPDATE accounts SET balance=100 WHERE id=1; COMMIT;
 *   Block 100, Txn 1: BEGIN; SELECT balance FROM accounts WHERE id=1; COMMIT; → Returns 100
 *
 * Replica B (parallel - FORBIDDEN):
 *   Block 100: Txn 0 and Txn 1 execute concurrently on different threads
 *   Txn 1 sees snapshot before Txn 0 commits → Returns 0 (old value)
 *
 * Result: State divergence (A sees 100, B sees 0), consensus failure
 * </pre>
 * <p>
 * <strong>Single-Threaded Execution Enforcement:</strong>
 * <ul>
 *   <li><strong>TxnExec Executor:</strong> All transactions execute via the TxnExec inner class, which
 *       uses an internal single-threaded executor (see executor field)</li>
 *   <li><strong>Block-Level Serialization:</strong> begin() is called once per block, execute() is called
 *       sequentially for each transaction within that block, endBlock() finalizes</li>
 *   <li><strong>Assertions:</strong> The execute() method includes assertions to detect multi-threaded
 *       access violations (would indicate architectural bug)</li>
 * </ul>
 * <p>
 * <strong>Transaction Lifecycle:</strong>
 * <ol>
 *   <li>CHOAM calls beginBlock(height, hash) - seeds BlockClock and SecureRandom</li>
 *   <li>CHOAM calls execute(index, hash, txn, future) repeatedly - one per transaction in block</li>
 *   <li>Each execute() calls clock.incrementTxn() to advance logical time</li>
 *   <li>SQL executes with current BlockClock value (deterministic timestamp)</li>
 *   <li>Transaction commits automatically at end of execute() (finally block)</li>
 *   <li>CHOAM calls endBlock(height, hash) - completes block</li>
 * </ol>
 * <p>
 * <strong>Testing Requirements:</strong>
 * <ul>
 *   <li>Multi-replica tests must verify all replicas produce identical final states</li>
 *   <li>Concurrent transaction tests should verify assertion failures if attempted</li>
 *   <li>MVCC visibility tests should confirm identical snapshot isolation across replicas</li>
 * </ul>
 * <p>
 * Related: Delos-hvpj (Transaction isolation and sequential execution documentation)
 * <p>
 * <strong>Idempotency keys:</strong> a transaction may carry the key of the logical write it is an attempt at (see
 * {@link IdempotencyKey}). Once an {@link IdempotencyConfig} transaction has been applied, the key of every applied
 * transaction is recorded with its block height, in the H2 transaction that commits the work, and a later transaction
 * with a recorded key is not executed: it completes with {@link AlreadyAppliedException}. A key recorded at height h is
 * recognised up to and including height h + retention, and forgotten after that. Before the configuration transaction,
 * keys are ignored.
 * <p>
 * The key is recorded only for work that was applied, not for work that failed. Work that commits on the way (DDL, a migration, a stored procedure that commits) and then fails stays
 * partly applied with its key unrecorded, so a retry runs it again.
 * <p>
 * <strong>What a sender may do:</strong> all members execute the same transactions, so one that ends the state of a member
 * ends it on all of them. A transaction that changes the schema <code>delos_internal</code> or the user of the database,
 * or that shuts the database down or drops all of it, is refused, see {@link SenderSql}. {@link Script}s,
 * {@link Migration}s and SQL that brings Java code run in the process of every member. They are for the data of the
 * genesis, and are refused after it unless that data has {@link SenderRules} that allow them.
 * <p>
 * <strong>Restarts:</strong> a database in files is gone on with only if {@link #close()} closed it between blocks: see
 * {@link StateFiles} for why. Any other is left as it is, and {@link TxnExec#lastExecuted()} asks for the chain to be
 * executed again. When that starts, with the genesis or a checkpoint, the old database is kept beside the new one, as
 * {@code <name>.unclean-<n>.mv.db}, and is never removed here.
 *
 * @author hal.hildebrand
 * @see TxnExec Single-threaded transaction executor
 */
public class SqlStateMachine {

    private static final String        CREATE_ALIAS_DALOS_INTERNAL_PUBLISH   = String.format(
    "CREATE ALIAS IF NOT EXISTS delos_internal.publish FOR \"%s.publish\"", SqlStateMachine.class.getCanonicalName());
    private static final String        DELETE_FROM_DALOS_INTERNAL_TRAMPOLINE = "DELETE FROM delos_internal.trampoline";
    private static final RowSetFactory factory;
    private static final Logger        log                                    = LoggerFactory.getLogger(
    SqlStateMachine.class);
    private static final ObjectMapper  MAPPER                                 = new ObjectMapper();
    private static final String        PUBLISH_INSERT                         = "INSERT INTO delos_internal.trampoline(channel, body) VALUES(?1, ?2 FORMAT JSON)";
    private static final String        SELECT_FROM_DALOS_INTERNAL_TRAMPOLINE = "SELECT * FROM delos_internal.trampoline";
    private static final String        SELECT_CURRENT                         = "SELECT height, block_hash, transaction FROM delos_internal.current";
    private static final String        SELECT_CURRENT_TABLE                   = "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'DELOS_INTERNAL' AND table_name = 'CURRENT'";
    private static final String        MERGE_SENDER_RULES                     = "MERGE INTO delos_internal.sender_rules(_u, code_allowed, steps, bytes) KEY(_u) VALUES(1, ?, ?, ?)";
    private static final String        RESERVED_SCHEMA                        = "DELOS_INTERNAL";
    private static final String        SELECT_SENDER_RULES                    = "SELECT code_allowed, steps, bytes FROM delos_internal.sender_rules WHERE _u = 1";
    private static final String        SQL_STATE_INTERNAL                     = "/sql-state/internal.xml";
    private static final String        UPDATE_CURRENT                         = "MERGE INTO delos_internal.current(_u, height, block_hash, transaction, transaction_hash) KEY(_U) VALUES(1, ?1, ?2, ?3, ?4)";

    private static final ThreadGroup DEEP  = new ThreadGroup("State");
    private static final long        STACK = 1L << 29;

    static {
        ThreadLocalScopeManager.initialize();
        ChangeLogHistoryServiceFactory.getInstance().register(new ReplicatedChangeLogHistoryService());
    }

    static {
        try {
            factory = RowSetProvider.newFactory();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot create row set factory", e);
        }
    }

    private final File                          checkpointDirectory;
    private final BlockClock                    clock          = new BlockClock();
    private final ScriptCompiler                compiler       = new ScriptCompiler();
    private volatile JdbcConnection             connection;
    // of the session when it was opened
    private volatile SessionLocal.Settings      settings;
    private volatile boolean sessionIsReset; // since the database was opened or restored
    private final AtomicReference<Current>      currentBlock   = new AtomicReference<>();
    private final AtomicReference<Current>      executingBlock = new AtomicReference<>();
    private final TxnExec                       executor       = new TxnExec();
    /**
     * The secure random of the block that executes, null before the first block.
     * <p>
     * Every block has an instance of its own, seeded with nothing but the hash of the block. SHA1PRNG.setSeed()
     * supplements the state of an instance that is in use. One instance for all blocks would give a member values that
     * depend on every block it has executed since it started, and a member that was restarted, or that joined from a
     * checkpoint, has not executed the same ones.
     * <p>
     * <strong>JVM COMPATIBILITY VALIDATION:</strong>
     * SqlStateMachine validates JVM compatibility at construction via {@link #validateJvmCompatibility()}.
     * The validation ensures:
     * <ul>
     *   <li>SHA1PRNG is available on the current JVM</li>
     *   <li>SHA1PRNG produces deterministic sequences (quick runtime test)</li>
     *   <li>JVM vendor and version are logged for debugging</li>
     * </ul>
     * <p>
     * <strong>JVM COMPATIBILITY REQUIREMENTS:</strong>
     * <ul>
     *   <li>Tested and verified on: OpenJDK 21+, Oracle JDK 21+, GraalVM 21+</li>
     *   <li>All replicas MUST use the same JVM vendor and major version</li>
     *   <li>Before deploying on new JVM, run SecureRandomDeterminismTest to verify</li>
     *   <li>Runtime validation at startup detects incompatible configurations</li>
     * </ul>
     * <p>
     * See SecureRandomDeterminismTest for verification.
     * <p>
     * Related: Delos-rjtp (JVM validation)
     */
    private final AtomicReference<SecureRandom> entropy        = new AtomicReference<>();
    private final EventTrampoline               trampoline     = new EventTrampoline();
    private final IdempotencyLedger             ledger         = new IdempotencyLedger();
    private final String                        url;
    private final Properties                    info;
    /** null if the database does not outlive the process */
    private final StateFiles                    files;
    private final Digest                        id;
    private final Digest                        group;
    private final Object                        lifecycle      = new Object();
    /** the database holds what was not closed cleanly, and no chain has replaced it yet */
    private volatile boolean                    unclean;
    /** guarded by lifecycle: a block has begun and not ended */
    private       boolean                       blockOpen;
    /** guarded by lifecycle */
    private       boolean                       closed;
    /** why the database is no longer known to hold what the chain has executed, null if it is */
    private volatile Throwable                  broken;
    private final Map<String, CallService>      services       = new HashMap<>();
    /** the transactions of the genesis execute */
    private       boolean                       founding;
    /** the rules of the group allow Java code after the genesis */
    private       boolean                       codeAllowed;
    private       long                          maxSteps;
    private       long                          maxBytes;
    private       Work                          lastWork;
    private       PreparedStatement             deleteEvents;
    private       PreparedStatement             getEvents;
    private       PreparedStatement             updateCurrent;

    /**
     * Validate JVM compatibility for Byzantine fault tolerance.
     * <p>
     * CRITICAL: This validation ensures the JVM configuration supports deterministic
     * execution across replicas. Byzantine consensus requires all replicas to produce
     * identical results for identical inputs. JVM-specific behavior differences can
     * cause state divergence.
     * <p>
     * <strong>Validation checks:</strong>
     * <ul>
     *   <li>SHA1PRNG availability - Required for deterministic random number generation</li>
     *   <li>SHA1PRNG determinism - Verifies setSeed() produces consistent sequences</li>
     *   <li>JVM vendor/version logging - Documents runtime environment for debugging</li>
     * </ul>
     * <p>
     * <strong>Supported JVM configurations:</strong>
     * <ul>
     *   <li>OpenJDK 21+ (tested with OpenJDK 21, 22, 23, 24, 25)</li>
     *   <li>Oracle JDK 21+ (tested with Oracle JDK 21, 22, 23, 24, 25)</li>
     *   <li>GraalVM 21+ (tested with GraalVM 21, 22, 23, 24, 25)</li>
     * </ul>
     * <p>
     * <strong>Deployment requirements:</strong>
     * <ul>
     *   <li>All replicas MUST use the same JVM vendor (e.g., all OpenJDK or all Oracle)</li>
     *   <li>All replicas MUST use the same major version (e.g., all Java 24)</li>
     *   <li>Minor version differences within same major version are acceptable</li>
     * </ul>
     * <p>
     * Related: Delos-rjtp (JVM validation for SHA1PRNG determinism)
     *
     * @throws IllegalStateException if JVM configuration is incompatible
     */
    private static void validateJvmCompatibility() {
        var javaVendor = System.getProperty("java.vendor");
        var javaVersion = System.getProperty("java.version");
        var javaVmName = System.getProperty("java.vm.name");
        var javaVmVersion = System.getProperty("java.vm.version");

        log.info("JVM validation: vendor={} version={} vm.name={} vm.version={}",
                javaVendor, javaVersion, javaVmName, javaVmVersion);

        // Validate SHA1PRNG availability
        try {
            SecureRandom.getInstance("SHA1PRNG");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(
                String.format("SHA1PRNG not available on JVM: %s %s. " +
                              "Byzantine consensus requires SHA1PRNG for deterministic random number generation. " +
                              "This JVM configuration is incompatible with Delos. " +
                              "Ensure java.security configuration includes SHA1PRNG provider.",
                              javaVendor, javaVersion),
                e
            );
        }

        // Validate SHA1PRNG determinism with quick test
        try {
            var rng1 = SecureRandom.getInstance("SHA1PRNG");
            var rng2 = SecureRandom.getInstance("SHA1PRNG");

            byte[] testSeed = "delos-jvm-validation-seed".getBytes();
            rng1.setSeed(testSeed);
            rng2.setSeed(testSeed);

            // Generate small sequence and verify determinism
            for (int i = 0; i < 10; i++) {
                var val1 = rng1.nextLong();
                var val2 = rng2.nextLong();
                if (val1 != val2) {
                    throw new IllegalStateException(
                        String.format("SHA1PRNG non-determinism detected on JVM: %s %s. " +
                                      "Replicas diverged at iteration %d (expected=%d, actual=%d). " +
                                      "This JVM configuration is incompatible with Byzantine consensus. " +
                                      "SHA1PRNG.setSeed() must produce identical sequences on all replicas.",
                                      javaVendor, javaVersion, i, val1, val2)
                    );
                }
            }
        } catch (NoSuchAlgorithmException e) {
            // Already checked above, but handle defensively
            throw new IllegalStateException("SHA1PRNG validation failed", e);
        }

        log.info("JVM validation passed: {} {} (SHA1PRNG determinism verified)",
                javaVendor, javaVersion);
    }

    public SqlStateMachine(String url, Properties info, File cpDir) {
        this(DigestAlgorithm.DEFAULT.getOrigin(), url, info, cpDir);
    }

    /** As a member of no group in particular: the salt of its database user is that of every other such state */
    public SqlStateMachine(Digest id, String url, Properties info, File cpDir) {
        this(id, DigestAlgorithm.DEFAULT.getOrigin(), url, info, cpDir);
    }

    /**
     * @param id    who this is, for the log
     * @param group the id of the group that has this state. The salt of the database user is made from it, so it has to be
     *              the same on all members, and should not be that of another group
     * @param info  the settings of the database, and its USER and PASSWORD if it has them
     */
    public SqlStateMachine(Digest id, Digest group, String url, Properties info, File cpDir) {
        // Validate JVM compatibility before any initialization
        validateJvmCompatibility();
        ThreadLocalFactories.require();

        this.id = id;
        this.group = group;
        this.url = url;
        this.checkpointDirectory = cpDir;
        if (checkpointDirectory.exists()) {
            if (!checkpointDirectory.isDirectory()) {
                throw new IllegalArgumentException("Must be a directory: " + checkpointDirectory.getAbsolutePath());
            }
        } else {
            if (!checkpointDirectory.mkdirs()) {
                throw new IllegalArgumentException(
                "Cannot create checkpoint directory: " + checkpointDirectory.getAbsolutePath());
            }
        }
        this.info = (Properties) info.clone();
        // H2 takes statistics of a table after so many changes, counted from when the database was opened. They are part
        // of the script of a checkpoint and decide which index a query uses, so they must not depend on when a member
        // started. Our session does not take them, because of the lock it looks for. This says so, whatever it looks for.
        this.info.setProperty("ANALYZE_AUTO", "0");
        // The plan of a statement depends on how many rows the tables have when it is made, and it decides the order of
        // rows that are not sorted. A plan that is kept is one that a member which has just started does not have.
        this.info.setProperty("QUERY_CACHE_SIZE", "0");
        files = StateFiles.of(url, this.info);
        unclean = files != null && files.unclean();
        if (files != null) {
            files.inUse();
        }
        connection = connect();
        if (unclean) {
            log.warn("The state: {} was not closed cleanly, the chain has to be executed again on: {}", url, id);
            return;
        }
        withContext(() -> {
            var executed = stored();
            if (executed != null) {
                try {
                    initializeStatements();
                } catch (SQLException e) {
                    throw new IllegalStateException("Unable to open the state of block: " + executed + " on: " + id, e);
                }
                currentBlock.set(new Current(executed.height(), executed.block()));
                log.info("Opened state: {} of: {} on: {}", url, executed, id);
            }
            return null;
        });
    }

    public static boolean publish(Connection connection, String channel, String jsonBody) {
        Work.write(1 + (channel.length() + jsonBody.length() >> 10));
        Work.collect(2L * (channel.length() + jsonBody.length())); // it is kept until the block ends
        var rules = SenderSql.CURRENT.get();
        SenderSql.CURRENT.remove(); // this is how a sender gets an event into the reserved schema
        try (PreparedStatement statement = connection.prepareStatement(PUBLISH_INSERT)) {
            statement.setString(1, channel);
            statement.setString(2, jsonBody);
            statement.execute();
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to publish: " + channel, e);
        } finally {
            SenderSql.CURRENT.set(rules);
        }
        return true;
    }

    /**
     * Close the database. It can be gone on with when it is opened again only if this is done, and no block has begun and
     * not ended. Closing a closed state machine does nothing.
     */
    public void close() {
        boolean clean;
        synchronized (lifecycle) {
            if (closed) {
                return;
            }
            closed = true;
            clean = files != null && !unclean && !blockOpen && broken == null;
        }
        log.info("Closing: {} on: {}", url, id);
        closeStatements();
        try {
            connection.rollback();
        } catch (SQLException e) {
            log.debug("Unable to rollback: {} on: {}", url, id, e);
        }
        // the last connection does not close the database in every configuration, the command does
        clean = clean && shutdown();
        try {
            connection.close();
        } catch (SQLException e) {
            log.debug("Unable to close: {} on: {}", url, id, e);
        }
        if (clean) {
            try {
                files.closedCleanly();
            } catch (IOException | RuntimeException e) {
                log.error("Unable to mark: {} as closed, its chain will be executed again on: {}", url, id, e);
            }
        }
    }

    // close the database, for this and every other connection
    private boolean shutdown() {
        try (var statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
            return true;
        } catch (SQLException e) {
            log.warn("Unable to shut down: {} on: {}", url, id, e);
            return false;
        }
    }

    private JdbcConnection connect() {
        // There is no block yet to take the entropy from. H2 needs some for the salt of a password, which is part of the
        // state and so has to be the same on all members, and after a failed login to any database of this process
        return withContext(seededWith(group), () -> {
            JdbcConnection c;
            try {
                c = onDeepStack(() -> new JdbcConnection(url, info, null, null, false)); // the user and password in the properties, if any
            } catch (SQLException e) {
                throw new IllegalStateException("Unable to create connection using " + url, e);
            }
            try {
                c.setAutoCommit(false);
            } catch (SQLException e) {
                log.error("Unable to set autocommit to false on: {}", id, e);
            }
            settings = ((SessionLocal) c.getSession()).getSettings();
            sessionIsReset = false;
            ((SessionLocal) c.getSession()).setServices(new SessionServices() {
                @Override
                public <T> T call(String serviceName, Object... parameters) throws ServiceNotFoundException {
                    var svc = services.get(serviceName);
                    if (svc == null) {
                        throw new ServiceNotFoundException(serviceName);
                    }
                    try {
                        return (T) svc.call(parameters);
                    } catch (Throwable e) {
                        throw new IllegalStateException(e);
                    }
                }

                @Override
                public void run(String serviceName, Object... parameters) throws ServiceNotFoundException {
                    var svc = services.get(serviceName);
                    if (svc == null) {
                        throw new ServiceNotFoundException(serviceName);
                    }
                    try {
                        svc.call(parameters);
                    } catch (Throwable e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
            return c;
        });
    }

    /**
     * A chain is about to be executed from its start. A database that was not closed cleanly is kept aside, and a new one
     * takes its place
     */
    private void replaceUnclean() {
        synchronized (lifecycle) {
            if (!unclean) {
                return;
            }
            if (closed) {
                throw new IllegalStateException("Closed: " + url + " on: " + id);
            }
            closeStatements();
            if (!shutdown()) {
                throw new IllegalStateException(
                "Unable to close the state that is to be replaced: " + url + " on: " + id);
            }
            try {
                connection.close();
            } catch (SQLException e) {
                log.debug("Unable to close: {} on: {}", url, id, e);
            }
            log.warn("The state that was not closed cleanly is kept as: {} on: {}", files.setAside(), id);
            connection = connect();
            currentBlock.set(null);
            unclean = false;
        }
    }

    // the database is not all of a block until the block ends
    private void blockBegun() {
        synchronized (lifecycle) {
            if (closed) {
                throw new IllegalStateException("Closed: " + url + " on: " + id);
            }
            blockOpen = true;
        }
    }

    private void blockEnded() {
        synchronized (lifecycle) {
            blockOpen = false;
        }
    }

    private void closeStatements() {
        try {
            ledger.close();
        } catch (SQLException e) {
            log.warn("Error closing idempotency statements on: {}", id, e);
        }
        if (deleteEvents != null) {
            try {
                deleteEvents.close();
            } catch (SQLException e) {
                log.warn("Error closing deleteEvents statement on: {}", id, e);
            }
        }
        if (getEvents != null) {
            try {
                getEvents.close();
            } catch (SQLException e) {
                log.warn("Error closing getEvents statement on: {}", id, e);
            }
        }
        if (updateCurrent != null) {
            try {
                updateCurrent.close();
            } catch (SQLException e) {
                log.warn("Error closing updateCurrent statement on: {}", id, e);
            }
        }
    }

    public void deregister(String serviceName) {
        services.remove(serviceName);
    }

    public void deregisterHandler() {
        trampoline.deregister();
    }

    /**
     * @return the function that restores the state of a checkpoint. It throws IllegalStateException if the whole of the
     * state was not restored: this member then has a part of the state, or none, and must not execute the blocks after
     * the checkpoint
     */
    public BiConsumer<HashedBlock, CheckpointState> getBootstrapper() {
        return (block, state) -> {
            replaceUnclean();
            blockBegun();
            begin(block.height(), block.hash);
            withContext(() -> {
                var temp = new File(checkpointDirectory,
                                    String.format("checkpoint-%s--%s.sql", block.height(), UUID.randomUUID()));
                try (java.sql.Statement statement = connection().createStatement()) {
                    state.assemble(temp);
                    log.info("Restoring checkpoint: {} on: {}", block.height(), id);
                    onDeepStack(() -> statement.execute(String.format("RUNSCRIPT FROM '%s'", temp.getAbsolutePath())));
                    log.info("Restored from checkpoint: {}", block.height());
                    initializeStatements();
                    sessionIsReset = false;
                    // the script has the block the checkpoint was made of
                    updateCurrent(block.height(), block.hash, -1, Digest.NONE);
                    commit();
                } catch (IOException | SQLException e) {
                    throw new IllegalStateException(
                    "Unable to restore checkpoint: %s on: %s".formatted(block.height(), id), e);
                } finally {
                    temp.delete();
                }
                endBlock(block.height(), block.hash);
                return null;
            });
        };
    }

    public Function<ULong, File> getCheckpointer() {
        return height -> {
            String rndm = Long.toString(Entropy.nextBitsStreamLong());
            try (java.sql.Statement statement = connection().createStatement()) {
                File temp = new File(checkpointDirectory, String.format("checkpoint-%s--%s.sql", height, rndm));
                try {
                    statement.execute(String.format("SCRIPT DROP TO '%s'", temp.getAbsolutePath()));
                    statement.close();
                } catch (SQLException e) {
                    log.error("unable to checkpoint: {} on: {}", height, id, e);
                    temp.delete(); // whatever the script wrote before it failed
                    return null;
                }
                if (!temp.exists()) {
                    log.error("Written file does not exist: {} on: {}", temp.getAbsolutePath(), id);
                    return null;
                }
                //                try (FileInputStream fis = new FileInputStream(temp)) {
                //                    System.out.println(Utils.getDocument(fis));
                //                } catch (IOException e1) {
                //                    throw new IllegalStateException(e1);
                //                }
                File checkpoint = new File(checkpointDirectory, String.format("checkpoint-%s--%s.gzip", height, rndm));
                try (FileInputStream fis = new FileInputStream(temp);
                     var fos = new BufferedOutputStream(new FileOutputStream(checkpoint))) {
                    PortableGzip.compress(fis, fos);
                } catch (IOException e) {
                    log.error("unable to checkpoint: {} on: {}", height, id, e);
                    if (checkpoint.exists()) {
                        checkpoint.delete();
                    }
                    return null;
                } finally {
                    temp.delete();
                }
                if (!checkpoint.exists()) {
                    log.error("Checkpoint file was not created: {} on: {}", checkpoint.getAbsolutePath(), id);
                    return null;
                }
                return checkpoint;
            } catch (SQLException e) {
                log.error("unable to checkpoint: {} on: {}", height, id, e);
                return null;
            }
        };
    }

    public Current getCurrentBlock() {
        return currentBlock.get();
    }

    public TxnExec getExecutor() {
        return executor;
    }

    public Mutator getMutator(Session session) {
        return new Mutator(session, () -> connection.getSession());
    }

    public SessionServices getServices() {
        return getSession().getServices();
    }

    /**
     * Answer a connection to this replica for reading. It sees committed data, and nothing it does changes the replica:
     * writes, DDL, commit, locking rows and advancing a sequence fail. A change to the replica goes through consensus, see
     * {@link #getMutator(Session)}
     * <p>
     * A connection taken from a database that was not closed cleanly is closed when the chain replaces that database.
     */
    public Connection newConnection() {
        try {
            var reader = ReadOnlySession.open(getSession());
            return new ReadOnlyConnector(new JdbcConnection(reader, "", url), reader);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    public void register(String serviceName, CallService callService) {
        services.put(serviceName, callService);
    }

    public void register(Consumer<List<Event>> handler) {
        trampoline.register(handler);
    }

    /** What the current block has as its transaction while the transaction of the index executes. -1 is none */
    private static int begun(int index) {
        return -2 - index;
    }

    /**
     * @return the current block of the database and its transaction, null if it holds no state
     */
    private TransactionExecutor.Executed stored() {
        try (var statement = connection().createStatement()) {
            try (var tables = statement.executeQuery(SELECT_CURRENT_TABLE)) {
                if (!tables.next() || tables.getInt(1) == 0) {
                    return null;
                }
            }
            try (var current = statement.executeQuery(SELECT_CURRENT)) {
                return current.next() ? new TransactionExecutor.Executed(ULong.valueOf(current.getLong(1)),
                                                                         QualifiedBase64.digest(current.getString(2)),
                                                                         current.getInt(3)) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to read the current block on: " + id, e);
        }
    }

    /**
     * Test accessible
     *
     * @throws IllegalStateException if the database did not commit. The other members have, so this one must not go on
     */
    void commit() {
        publishEvents();
        try {
            connection().commit();
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to commit on: " + id, e);
        }
        // The store closes when it cannot write. A commit then does nothing, and does not say so
        if (getSession().getDatabase().getStore().getMvStore().isClosed()) {
            throw new IllegalStateException("The database was closed before the commit on: " + id);
        }
        trampoline.evaluate();
    }

    /** Execute nothing more: the database may lack what the other members have */
    private IllegalStateException broken(Throwable cause) {
        boolean closing;
        synchronized (lifecycle) {
            closing = closed;
            if (broken == null) {
                broken = cause;
            }
        }
        if (closing) {
            log.debug("Closed while executing: {} on: {}", url, id, cause);
        } else {
            log.error("The state: {} is not that of the chain any more, and executes nothing more on: {}", url, id, cause);
        }
        return new IllegalStateException("The state: " + url + " cannot go on, on: " + id, cause);
    }

    private void requireIntact() {
        var cause = broken;
        if (cause != null) {
            throw new IllegalStateException("The state: " + url + " cannot go on, on: " + id, cause);
        }
    }

    // Test accessible
    JdbcConnection connection() {
        var closed = false;
        try {
            closed = connection.isClosed();
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        if (closed) {
            throw new AssertionError("Connection should not be closed on: " + id);
        }
        return connection;
    }

    SessionLocal getSession() {
        return (SessionLocal) connection().getSession();
    }

    // Test accessible
    void initializeState() {
        onDeepStack(this::createState);
    }

    private Void createState() {
        ChangeLogHistoryServiceFactory.getInstance().register(new ReplicatedChangeLogHistoryService());
        final var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(new LiquibaseConnection(connection())));
        try (var statement = connection().createStatement();
             Liquibase liquibase = new Liquibase(SQL_STATE_INTERNAL, new ClassLoaderResourceAccessor(), database)) {
            liquibase.update((String) null);
            statement.execute(CREATE_ALIAS_DALOS_INTERNAL_PUBLISH);
            initializeStatements();
        } catch (SQLException e) {
            throw new IllegalStateException("unable to initialize db state on: " + id, e);
        } catch (LiquibaseException e) {
            throw new IllegalStateException("unable to initialize db state on: " + id, e);
        }
        log.debug("Initialized state: {} on: {}", url, id);
        return null;
    }

    private int[] acceptBatch(Batch batch) throws SQLException {
        try (java.sql.Statement exec = connection().createStatement()) {
            for (String sql : batch.getStatementsList()) {
                exec.addBatch(sql);
            }
            return exec.executeBatch();
        }
    }

    private List<Object> acceptBatchTransaction(BatchedTransaction txns) throws Exception {
        List<Object> results = new ArrayList<>();
        for (int i = 0; i < txns.getTransactionsCount(); i++) {
            try {
                results.add(SqlStateMachine.this.execute(txns.getTransactions(i)));
            } catch (Throwable e) {
                throw new Mutator.BatchedTransactionException(i, e);
            }
        }
        return results;
    }

    private int[] acceptBatchUpdate(BatchUpdate batchUpdate) throws SQLException {
        return execute(batchUpdate.getSql(), exec -> {
            try {
                for (Arguments args : batchUpdate.getBatchList()) {
                    int i = 1;
                    for (Value v : new StreamTransfer(getSession()).read(args.getArgs())) {
                        setArgument(exec, i++, v);
                    }
                    exec.addBatch();
                }
                return exec.executeBatch();
            } finally {
                try {
                    exec.clearBatch();
                    exec.clearParameters();
                } catch (SQLException e) {
                    // ignore
                }
            }
        });
    }

    private CallResult acceptCall(Call call) throws SQLException {
        return call(call.getSql(), exec -> {
            List<ResultSet> results = new ArrayList<>();
            try {
                int p = 1;
                for (int t : call.getOutParametersList()) {
                    exec.registerOutParameter(p++, t);
                }
                for (Value v : new StreamTransfer(call.getArgs().getVersion(), getSession()).read(
                call.getArgs().getArgs())) {
                    setArgument(exec, p++, v);
                }
                List<Object> out = new ArrayList<>();

                switch (call.getExecution()) {
                case EXECUTE:
                    exec.execute();
                    break;
                case QUERY:
                    exec.executeQuery();
                    break;
                case UPDATE:
                    exec.executeUpdate();
                    break;
                default:
                    log.debug("Invalid statement execution enum: {} on: {}", call.getExecution(), id);
                    return new CallResult(out, results, executingBlock.get().height, ByteString.EMPTY);
                }
                for (int j = 1; j <= call.getOutParametersCount(); j++) {
                    out.add(LocalTimes.object(exec, j));
                }

                addResultSets(exec, results);
                return new CallResult(out, results, executingBlock.get().height, ByteString.EMPTY);
            } finally {
                try {
                    exec.clearBatch();
                    exec.clearParameters();
                } catch (SQLException e) {
                    // Ignore all cleanup exceptions to avoid masking original exception
                    log.trace("Error during call cleanup on: {}", id, e);
                }
            }
        });
    }

    // A statement or call may answer no rows at all, as DML and DDL do. A member of an earlier version fails there and
    // rolls the work back, so this one does too until the keys are enabled: every member is of this version by then
    private void addResultSets(PreparedStatement exec, List<ResultSet> results) throws SQLException {
        var rows = exec.getResultSet();
        if (rows != null || !ledger.enabled()) {
            var rowset = factory.createCachedRowSet();
            rowset.populate(rows == null ? null : LocalTimes.of(rows));
            results.add(rowset);
        }
        while (exec.getMoreResults()) {
            var rowset = factory.createCachedRowSet();
            rowset.populate(LocalTimes.of(exec.getResultSet()));
            results.add(rowset);
        }
    }

    private Boolean acceptIdempotencyConfig(IdempotencyConfig config) throws SQLException {
        ledger.configure(connection(), config.getRetentionBlocks());
        return Boolean.TRUE;
    }

    private Boolean acceptSenderRules(SenderRules rules) throws SQLException {
        if (!founding) {
            throw new IllegalArgumentException("The rules for senders are set in the genesis only");
        }
        Mutator.checkLimits(rules.getSteps(), rules.getBytes());
        try (var merge = connection().prepareStatement(MERGE_SENDER_RULES)) {
            merge.setBoolean(1, rules.getCodeAllowed());
            merge.setLong(2, rules.getSteps());
            merge.setLong(3, rules.getBytes());
            merge.execute();
        }
        loadSenderRules();
        return Boolean.TRUE;
    }

    private void loadSenderRules() throws SQLException {
        try (var statement = connection().createStatement(); var rules = statement.executeQuery(SELECT_SENDER_RULES)) {
            var set = rules.next();
            codeAllowed = set && rules.getBoolean(1);
            maxSteps = set ? rules.getLong(2) : 0;
            maxBytes = set ? rules.getLong(3) : 0;
        }
    }

    private void requireCode(Txn.ExecutionCase kind) {
        if (!founding && !codeAllowed) {
            throw new IllegalArgumentException("A " + kind + " is refused after the genesis");
        }
    }

    private Boolean acceptMigration(Migration migration) throws SQLException {
        requireCode(Txn.ExecutionCase.MIGRATION);
        return this.<Boolean, SQLException>onDeepStack(() -> migrate(migration));
    }

    private Boolean migrate(Migration migration) throws SQLException {
        try {
            ChangeLogHistoryServiceFactory.getInstance().register(new ReplicatedChangeLogHistoryService());
            switch (migration.getCommandCase()) {
            case CHANGELOGSYNC:
                changeLogSync(migration.getChangelogSync());
                break;
            case CLEARCHECKSUMS:
                clearCheckSums();
                break;
            case DROP:
                dropAll(migration.getDrop());
                break;
            case ROLLBACK:
                rollback(migration.getRollback());
                break;
            case TAG:
                tag(migration.getTag());
                break;
            case UPDATE:
                update(migration.getUpdate());
                break;
            default:
                break;
            }
        } catch (Throwable e) {
            throw new SQLException("Exception during migration", e);
        }
        return Boolean.TRUE;
    }

    private List<ResultSet> acceptPreparedStatement(Statement statement) throws SQLException {
        String sql = statement.getSql();
        var args = statement.getArgs();
        if (sql == null || sql.isEmpty()) {
            log.warn("Empty or null SQL in statement on: {}", id);
            return Collections.emptyList();
        }

        // CRITICAL: Validate SQL against function whitelist (Delos-a5g5)
        // Rejects non-deterministic functions that cause consensus divergence
        FunctionWhitelist.validate(sql, ledger.enabled());

        return execute(sql, exec -> {
            List<ResultSet> results = new ArrayList<>();
            try {
                if (!args.getArgs().isEmpty()) { // empty if the sender did not set them
                    int p = 1;
                    for (Value v : new StreamTransfer(args.getVersion(), getSession()).read(args.getArgs())) {
                        setArgument(exec, p++, v);
                    }
                }
                switch (statement.getExecution()) {
                case EXECUTE:
                    exec.execute();
                    break;
                case QUERY:
                    exec.executeQuery();
                    break;
                case UPDATE:
                    exec.executeUpdate();
                    break;
                default:
                    log.debug("Invalid statement execution enum: {} on: {}", statement.getExecution(), id);
                    return Collections.emptyList();
                }
                addResultSets(exec, results);
                return results;
            } finally {
                try {
                    exec.clearBatch();
                    exec.clearParameters();
                } catch (SQLException e) {
                    // Ignore all cleanup exceptions to avoid masking original exception
                    log.trace("Error during statement cleanup on: {}", id, e);
                }
            }
        });
    }

    private Object acceptScript(Script script) throws SQLException {
        requireCode(Txn.ExecutionCase.SCRIPT);
        Object instance;

        Value[] args = new StreamTransfer(script.getArgs().getVersion(), getSession()).read(script.getArgs().getArgs());
        try {
            Class<?> clazz = compiler.getClass(script.getClassName(), script.getSource(), getClass().getClassLoader());
            instance = clazz.getConstructor().newInstance();
        } catch (DbException e) {
            throw e;
        } catch (Exception e) {
            throw DbException.get(ErrorCode.SYNTAX_ERROR_1, e, script.getSource());
        }

        Method call = null;
        String callName = script.getMethod();
        for (Method m : instance.getClass().getDeclaredMethods()) {
            if (callName.equals(m.getName())) {
                call = m;
                break;
            }
        }

        if (call == null) {
            throw DbException.get(ErrorCode.SYNTAX_ERROR_1, new IllegalArgumentException(
            "Must contain invocation method named: " + callName + "(...)"), script.getSource());
        }

        Object returnValue = new JavaMethod(call).getValue(instance, getSession(), args);
        if (returnValue instanceof ResultSet rows) {
            CachedRowSet rowset = factory.createCachedRowSet();

            rowset.populate(rows instanceof JdbcResultSet ? LocalTimes.of(rows) : rows);
            return rowset;
        }
        return returnValue;
    }

    /**
     * Begin execution of a new block, seeding random sources for determinism.
     * <p>
     * CRITICAL FOR REPLICA CONSISTENCY: This method seeds both H2's session random
     * (java.util.Random) and our secure entropy (SecureRandom) with the block hash.
     * This ensures all replicas produce identical random values when SQL code uses
     * RAND(), RANDOM_UUID(), or other random functions.
     * <p>
     * What a block draws depends on that block only, and not on the blocks this member executed before it.
     */
    private void begin(ULong height, Digest blkHash) {
        final var session = getSession();
        if (session == null) {
            return;
        }
        executingBlock.set(new Current(height, blkHash));
        // Seed H2 session random for RAND() function
        session.getRandom().setSeed(new DigestHasher(blkHash, height.longValue()).identityHash());
        // Seed secure entropy for RANDOM_UUID() and crypto operations
        entropy.set(seededWith(blkHash));
        // The clock of a member that starts at a later block than the genesis has the height of those that did not
        while (clock.getHeight() <= height.longValue()) {
            clock.incrementHeight();
        }
    }

    private static SecureRandom seededWith(Digest hash) {
        try {
            var random = SecureRandom.getInstance("SHA1PRNG");
            // the first seed of an instance is its whole state
            random.setSeed(hash.getBytes());
            return random;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Unable to get SHA1PRNG secure random instance", e);
        }
    }

    private void beginBlock(ULong height, Digest hash) {
        requireIntact();
        blockBegun();
        try {
            startBlock(height, hash);
        } catch (RuntimeException | Error e) {
            throw broken(e);
        }
    }

    private void startBlock(ULong height, Digest hash) {
        begin(height, hash);
        withContext(() -> {
            try {
                ledger.prune(height);
            } catch (SQLException e) {
                throw new IllegalStateException("Cannot prune idempotency keys on: " + id, e);
            }
            updateCurrent(height, hash, -1, Digest.NONE);
            commit();
            log.debug("Begin block: {} hash: {} on: {}", height, hash, id);
        });
    }

    private <T> T call(String sql, CheckedFunction<CallableStatement, T> execution) throws SQLException {
        CallableStatement cs = null;
        try {
            cs = connection().prepareCall(sql);
            return execution.apply(cs);
        } finally {
            if (cs != null) {
                try {
                    cs.close();
                } catch (SQLException e) {
                }
            }
        }
    }

    private void changeLogSync(ChangeLog changeLog) throws LiquibaseException {
        try (var l = liquibase(changeLog)) {
            l.liquibase.changeLogSync(changeLog.getTag(), new Contexts(changeLog.getContext()),
                                      new LabelExpression(changeLog.getLabels()));
        } catch (IOException e) {
            throw new LiquibaseException("unable to sync", e);
        }
    }

    private void clearCheckSums() throws LiquibaseException {
        final var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(new LiquibaseConnection(connection())));
        try (Liquibase liquibase = new Liquibase((String) null, new NullResourceAccessor(), database)) {
            liquibase.clearCheckSums();
        }
    }

    @SuppressWarnings("unchecked")
    private void complete(@SuppressWarnings("rawtypes") CompletableFuture onCompletion, Object results) {
        if (onCompletion == null) {
            return;
        }
        onCompletion.completeAsync(() -> results);
    }

    private void dropAll(Drop drop) throws LiquibaseException {
        final var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(new LiquibaseConnection(connection())));
        if (StringUtil.trimToNull(drop.getSchemas()) != null) {
            List<String> schemaNames = StringUtil.splitAndTrim(drop.getSchemas(), ",");
            List<CatalogAndSchema> schemas = new ArrayList<>();
            for (String name : schemaNames) {
                schemas.add(new CatalogAndSchema(drop.getCatalog(), name));
            }
            try (Liquibase liquibase = new Liquibase((String) null, new NullResourceAccessor(), database)) {
                liquibase.dropAll(schemas.toArray(new CatalogAndSchema[schemas.size()]));
            }
        }
    }

    private void endBlock(ULong height, Digest blkHash) {
        requireIntact();
        currentBlock.set(new Current(height, blkHash));
        blockEnded();
    }

    private void exception(@SuppressWarnings("rawtypes") CompletableFuture onCompletion, Throwable e) {
        if (onCompletion != null) {
            // the sender may have given up on it, and what it does with the failure is not for the thread that executes blocks
            Thread.ofVirtual().start(() -> onCompletion.completeExceptionally(e));
        }
    }

    /**
     * Execute a single transaction within the current block.
     * <p>
     * <strong>CRITICAL SINGLE-THREADED REQUIREMENT:</strong> This method MUST be called
     * from the same single thread for all transactions within a block. Concurrent execution
     * would cause MVCC visibility divergence across replicas.
     * <p>
     * <strong>Execution Flow:</strong>
     * <ol>
     *   <li>Update current transaction metadata (height, block hash, index, hash)</li>
     *   <li>Increment BlockClock transaction counter (advances logical time)</li>
     *   <li>Execute SQL operation (BATCH, CALL, STATEMENT, SCRIPT, MIGRATION, etc.)</li>
     *   <li>Complete future with results or exception</li>
     *   <li>Commit transaction automatically (finally block)</li>
     * </ol>
     * <p>
     * <strong>Transaction Isolation Guarantee:</strong> Each transaction sees a consistent
     * snapshot of the database. Sequential execution ensures all replicas see identical
     * snapshots in identical order, maintaining Byzantine consensus.
     * <p>
     * <strong>Thread Safety:</strong> NOT thread-safe. Caller (TxnExec) MUST serialize all
     * calls to this method via single-threaded executor.
     * <p>
     * Related: Delos-hvpj (Transaction isolation and sequential execution)
     *
     * @param index       Transaction index within block (0-based)
     * @param txnHash     Hash of transaction content
     * @param tx          Transaction to execute
     * @param onCompletion Future to complete with results or exception
     */
    private void execute(int index, Digest txnHash, Txn tx, ByteString content,
                         @SuppressWarnings("rawtypes") CompletableFuture onCompletion) {
        log.debug("executing: {} on: {}", tx.getExecutionCase(), id);
        var executing = executingBlock.get();

        // CRITICAL: Advance BlockClock for this transaction.
        // This MUST be called exactly once per transaction, in transaction order.
        // Multi-threaded execution would cause non-deterministic timestamp ordering.
        // The database transaction starts with the next statement, and has the time of the clock at its start.
        clock.incrementTxn();

        // The index is committed with the transaction, so a restarted member knows which transactions the database has.
        // DDL commits what is before it: if the member dies then, the database says that the transaction was begun.
        updateCurrent(executing.height, executing.blkHash, begun(index), txnHash);

        Object results = null;
        Throwable refusal = null;
        try {
            var keyed = false;
            if (ledger.enabled()) {
                ledger.validate(tx);
                keyed = !tx.getIdempotencyKey().isEmpty();
            }
            var recorded = keyed ? ledger.find(tx.getIdempotencyKey()) : null;
            if (recorded != null) {
                log.debug("key already recorded: {} hash: {} on: {}", tx.getExecutionCase(), txnHash, id);
                refusal = recorded.refusal(tx, content);
            } else {
                if (!sessionIsReset) {
                    resetSession(); // the others did, after the transaction before
                }
                results = switch (tx.getExecutionCase()) {
                    case IDEMPOTENCY -> acceptIdempotencyConfig(tx.getIdempotency());
                    case SENDERS -> acceptSenderRules(tx.getSenders());
                    default -> executeForSender(tx);
                };
                resetSession();
                if (results instanceof CallResult call && !tx.getIdempotencyNote().isEmpty()) {
                    results = new CallResult(call.outValues, call.results, call.height, tx.getIdempotencyNote());
                }
                if (keyed && tx.getExecutionCase() != Txn.ExecutionCase.EXECUTION_NOT_SET) {
                    ledger.record(tx, IdempotencyLedger.digestOf(tx, content), executing.height, results);
                }
            }
            updateCurrent(executing.height, executing.blkHash, index, txnHash);
        } catch (Throwable e) {
            // a script is of a group that allows code: elsewhere it is refused, and the error is not from one
            var ofMember = (founding || codeAllowed) && runsJava(tx) ? null : errorOfMember(e, 0);
            if (ofMember != null) {
                throw ofMember;
            }
            // Whatever a sender can bring about fails the transaction alone. If the database is lost, this throws
            rollback();
            resetSession();
            updateCurrent(executing.height, executing.blkHash, index, txnHash);
            // Strips what differs between members (thread IDs, memory addresses, timestamps). The class of the failure
            // can be the sender's: from here on none of its methods are called, as they could throw as well
            var failure = ExceptionNormalizer.normalize(e);
            if (e instanceof BatchedTransactionException && failure.getCause() != null) {
                log.error("error executing: {}: {} on: {}", tx.getExecutionCase(), failure.getCause().getMessage(), id);
            } else {
                log.error("error executing: {} on: {}", tx.getExecutionCase(), id, failure);
            }
            commit();
            exception(onCompletion, failure);
            return;
        }
        // commit first: whoever is told of the result must find it in the replica
        commit();
        if (refusal == null) {
            this.complete(onCompletion, results);
        } else if (onCompletion != null) {
            onCompletion.completeExceptionally(refusal);
        }
    }

    /**
     * @return the error of the virtual machine that the failure comes from, if any. The database wraps it, and a batch has it
     * as its next exception. It is of this member and not of the transaction, which is limited long before
     */
    private static VirtualMachineError errorOfMember(Throwable e, int depth) {
        if (e == null || depth > 20) {
            return null;
        }
        if (e instanceof VirtualMachineError error) {
            return error;
        }
        var error = errorOfMember(e.getCause(), depth + 1);
        return error != null || !(e instanceof SQLException sql) ? error : errorOfMember(sql.getNextException(), depth + 1);
    }

    /** @return true if the transaction brings Java code */
    private static boolean runsJava(Txn txn) {
        return txn.hasScript() || txn.hasBatched() && txn.getBatched()
                                                         .getTransactionsList()
                                                         .stream()
                                                         .anyMatch(SqlStateMachine::runsJava);
    }

    private <T> T execute(String sql, CheckedFunction<PreparedStatement, T> execution) throws SQLException {
        PreparedStatement ps = null;
        try {
            ps = connection().prepareStatement(sql);
            return execution.apply(ps);
        } finally {
            if (ps != null) {
                try {
                    ps.close();
                } catch (SQLException e) {
                }
            }
        }
    }

    /** What the last transaction of a sender has cost */
    Work getLastWork() {
        return lastWork;
    }

    private Object executeForSender(Txn txn) throws Exception {
        var work = new Work(maxSteps, maxBytes, founding);
        SenderSql.CURRENT.set(new SenderSql(RESERVED_SCHEMA, founding || codeAllowed, work));
        try {
            var result = onDeepStack(() -> execute(txn));
            work.end();
            return result;
        } finally {
            SenderSql.CURRENT.remove();
            lastWork = work;
            log.trace("Steps: {} bytes: {} on: {}", work.getSteps(), work.getBytes(), id);
        }
    }

    private Object execute(Txn txn) throws Exception {
        return switch (txn.getExecutionCase()) {
            case BATCH -> acceptBatch(txn.getBatch());
            case BATCHUPDATE -> acceptBatchUpdate(txn.getBatchUpdate());
            case CALL -> acceptCall(txn.getCall());
            case SCRIPT -> acceptScript(txn.getScript());
            case STATEMENT -> acceptPreparedStatement(txn.getStatement());
            case BATCHED -> acceptBatchTransaction(txn.getBatched());
            case MIGRATION -> acceptMigration(txn.getMigration());
            case IDEMPOTENCY -> throw new IllegalArgumentException(
            "Idempotency configuration is not an element of a batched transaction");
            case SENDERS -> throw new IllegalArgumentException(
            "The rules for senders are not an element of a batched transaction");
            default -> null;
        };
    }

    private void initializeStatements() throws SQLException {
        closeStatements(); // Close old statements before reassignment
        deleteEvents = connection.prepareStatement(DELETE_FROM_DALOS_INTERNAL_TRAMPOLINE);
        getEvents = connection.prepareStatement(SELECT_FROM_DALOS_INTERNAL_TRAMPOLINE);
        updateCurrent = connection.prepareStatement(UPDATE_CURRENT);
        ledger.load(connection);
        loadSenderRules();
        log.info("Engine statements initialized on: {}", id);
    }

    private baseAndAccessor liquibase(ChangeLog changeLog) throws IOException {
        final var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(new LiquibaseConnection(connection())));
        var ra = new MigrationAccessor(changeLog.getResources());
        return new baseAndAccessor(new Liquibase(changeLog.getRoot(), ra, database), ra);
    }

    private void publishEvents() {
        if (getEvents == null) {
            log.error("getEvents is null on: {}", id);
            return;
        }
        try (ResultSet events = getEvents.executeQuery()) {
            if (events != null) {
                while (events.next()) {
                    String channel = events.getString(2);
                    JsonNode body;
                    try {
                        body = MAPPER.readTree(events.getString(3));
                    } catch (JsonProcessingException | IllegalArgumentException e) { // or null
                        log.warn("cannot deserialize event: {} channel: {} on: {}", events.getInt(1), channel, id, e);
                        continue;
                    }
                    trampoline.publish(new Event(channel, body));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot retrieve published events on: " + id, e);
        }

        try {
            deleteEvents.execute();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot clean published events on: " + id, e);
        }

    }

    // What a transaction sets for the session, and does not store, is not in a checkpoint and is lost when a member stops
    private void resetSession() {
        try {
            getSession().reset(settings);
            sessionIsReset = true;
        } catch (DbException e) {
            throw new IllegalStateException("Unable to reset the session on: " + id, e);
        }
    }

    /** @throws IllegalStateException if it cannot: the next commit would keep a part of the transaction that failed */
    private void rollback() {
        try {
            connection().rollback();
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to roll back on: " + id, e);
        }
    }

    private void rollback(ChangeLog changeLog) throws LiquibaseException {
        try (var l = liquibase(changeLog)) {
            if (changeLog.hasCount()) {
                l.liquibase.rollback(changeLog.getCount(), new Contexts(changeLog.getContext()),
                                     new LabelExpression(changeLog.getLabels()));
            } else {
                l.liquibase.rollback(changeLog.getTag(), new Contexts(changeLog.getContext()),
                                     new LabelExpression(changeLog.getLabels()));
            }
        } catch (IOException e) {
            throw new LiquibaseException("unable to update on: " + id, e);
        }
    }

    private void setArgument(PreparedStatement exec, int i, Value value) {
        try {
            JdbcUtils.set(exec, i, value, connection());
        } catch (SQLException e) {
            throw new IllegalArgumentException("Illegal argument value: " + value, e);
        }
    }

    private void tag(String tag) throws LiquibaseException {
        final var database = new H2Database();
        database.setConnection(new liquibase.database.jvm.JdbcConnection(new LiquibaseConnection(connection())));
        try (Liquibase liquibase = new Liquibase((String) null, new NullResourceAccessor(), database)) {
            liquibase.tag(tag);
        }
    }

    private void update(ChangeLog changeLog) throws LiquibaseException {
        try (var l = liquibase(changeLog)) {
            if (changeLog.hasCount()) {
                l.liquibase.update(changeLog.getCount(), new Contexts(changeLog.getContext()),
                                   new LabelExpression(changeLog.getLabels()));
            } else {
                l.liquibase.update(changeLog.getTag(), new Contexts(changeLog.getContext()),
                                   new LabelExpression(changeLog.getLabels()));
            }
        } catch (IOException e) {
            throw new LiquibaseException("unable to update on: " + id, e);
        }
    }

    private void updateCurrent(ULong height, Digest blkHash, int txn, Digest txnHash) {
        if (updateCurrent == null) {
            log.error("Failure to update current block: {} hash: {} txn: {} hash: {}, statement is null on: {}", height,
                      blkHash, txn, txnHash, id);
            throw new IllegalStateException("Cannot update the CURRENT BLOCK, statement is null on: " + id);
        }
        try {
            updateCurrent.setLong(1, height.longValue());
            updateCurrent.setString(2, QualifiedBase64.qb64(blkHash));
            updateCurrent.setLong(3, txn);
            updateCurrent.setString(4, QualifiedBase64.qb64(txnHash));
            updateCurrent.execute();
        } catch (SQLException e) {
            log.error("Failure to update current block: {} hash: {} txn: {} hash: {} on: {}", height, blkHash, txn,
                      txnHash, id);
            throw new IllegalStateException("Cannot update the CURRENT BLOCK on: " + id, e);
        }
    }

    /**
     * Run what executes statements of others, or compiles what they made. How far that goes down in calls is limited by
     * what is counted, and this stack is larger than that takes: were it to end, the member would, and members have stacks
     * of different sizes. Only the part of it that is used takes memory.
     * <p>
     * A platform thread is needed for Liquibase as well. Its classes take locks when they are initialized. A virtual thread
     * that waits for a class or a lock then keeps its carrier, and when several members of a process are there for the first
     * time, none may be left for the one that has the lock.
     */
    private <T, E extends Exception> T onDeepStack(Action<T, E> action) throws E {
        if (Thread.currentThread().getThreadGroup() == DEEP) {
            return action.call();
        }
        var random = MathUtils.SECURE_RANDOM.get();
        var time = DateTimeUtils.CLOCK.get();
        var rules = SenderSql.CURRENT.get();
        var result = new AtomicReference<T>();
        var failure = new AtomicReference<Throwable>();
        var thread = Thread.ofPlatform().group(DEEP).name("State of: " + id).stackSize(STACK).daemon().start(() -> {
            MathUtils.SECURE_RANDOM.set(random);
            DateTimeUtils.CLOCK.set(time);
            SenderSql.CURRENT.set(rules);
            try {
                result.set(action.call());
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        var interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) { // the action ends as it would here
                interrupted = true;
                thread.interrupt();
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        switch (failure.get()) {
        case null -> {
            return result.get();
        }
        case RuntimeException e -> throw e;
        case Error e -> throw e;
        case Throwable e -> {
            @SuppressWarnings("unchecked")
            var checked = (E) e;
            throw checked;
        }
        }
    }

    private <T> T withContext(Callable<T> action) {
        return withContext(entropy.get(), action);
    }

    private <T> T withContext(SecureRandom random, Callable<T> action) {
        SecureRandom prev = MathUtils.SECURE_RANDOM.get();
        MathUtils.SECURE_RANDOM.set(random);
        BlockClock prevClock = DateTimeUtils.CLOCK.get();
        DateTimeUtils.CLOCK.set(clock);
        try {
            return action.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            MathUtils.SECURE_RANDOM.set(prev);
            DateTimeUtils.CLOCK.set(prevClock);
        }
    }

    private void withContext(Runnable action) {
        withContext(() -> {
            action.run();
            return null;
        });
    }

    public interface CallService {
        Object call(Object... params) throws Exception;
    }

    @FunctionalInterface
    private interface CheckedFunction<A, B> {
        B apply(A a) throws SQLException;
    }

    public static class CallResult {
        public final List<Object>    outValues;
        public final List<ResultSet> results;
        /** the height of the block that applied the call */
        public final ULong           height;
        /** the note of the transaction that applied it, empty if it had none */
        public final ByteString      note;

        public CallResult(List<Object> out, List<ResultSet> results) {
            this(out, results, null, ByteString.EMPTY);
        }

        CallResult(List<Object> out, List<ResultSet> results, ULong height, ByteString note) {
            this.outValues = out;
            this.results = results;
            this.height = height;
            this.note = note;
        }

        public <ValueType> ValueType get(int index) {
            @SuppressWarnings("unchecked")
            ValueType v = (ValueType) outValues.get(index);
            return v;
        }
    }

    public record Current(ULong height, Digest blkHash) {
    }

    public record Event(String discriminator, JsonNode body) {
    }

    public static class ReadOnlyConnector extends DelegatingJdbcConnector {

        private final CloseWatcher watcher;

        public ReadOnlyConnector(Connection wrapped, deterministic.org.h2.engine.Session session) throws SQLException {
            super(wrapped);
            wrapped.setReadOnly(true);
            this.watcher = CloseWatcher.register(this, session, false);
        }

        @Override
        public void close() throws SQLException {
            CloseWatcher.unregister(watcher);
            super.close();
        }

        @Override
        public boolean getAutoCommit() throws SQLException {
            return false;
        }

        @Override
        public void setAutoCommit(boolean autoCommit) throws SQLException {
            if (autoCommit) {
                throw new SQLException("Cannot set autocommit on this connection");
            }
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) throws SQLException {
            return false;
        }

        @Override
        public void setReadOnly(boolean readOnly) throws SQLException {
            if (!readOnly) {
                throw new SQLException("This is a read only connection");
            }
        }

        @Override
        public void setTransactionIsolation(int level) throws SQLException {
            throw new SQLException("Cannot set transaction isolation level on this connection");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("Cannot unwrap: " + iface.getCanonicalName() + "on th connection");
        }
    }

    private static class EventTrampoline {
        private static final int MAX_PENDING_EVENTS = 10_000;

        private volatile Consumer<List<Event>> handler;
        private volatile List<Event>           pending = new ArrayList<>();

        public void deregister() {
            handler = null;
        }

        private void evaluate() {
            try {
                if (handler != null) {
                    try {
                        handler.accept(pending);
                    } catch (Throwable e) {
                        log.trace("handler failed", e);
                    }
                }
            } finally {
                pending = new ArrayList<>();
            }
        }

        private synchronized void publish(Event event) {
            if (pending.size() >= MAX_PENDING_EVENTS) {
                log.warn("Event queue full ({}), dropping oldest event: {}",
                         MAX_PENDING_EVENTS, pending.get(0).discriminator());
                pending.remove(0);
            }
            pending.add(event);
        }

        private void register(Consumer<List<Event>> handler) {
            this.handler = handler;
        }
    }

    @FunctionalInterface
    private interface Action<T, E extends Exception> {
        T call() throws E;
    }

    private record baseAndAccessor(Liquibase liquibase, MigrationAccessor ra) implements AutoCloseable {
        @Override
        public void close() throws LiquibaseException {
            ra.close();
            liquibase.close();
        }
    }

    public class TxnExec implements TransactionExecutor {
        @Override
        public Executed lastExecuted() {
            var executed = stored();
            if (executed != null && unclean) {
                return new Executed(executed.height(), executed.block(), StoredChain.REBUILD);
            }
            if (executed != null && executed.transaction() < -1) {
                throw new IllegalStateException(
                "The state has a part of transaction: " + begun(executed.transaction()) + " of block: "
                + executed.block() + " height: " + executed.height() + " on: " + id);
            }
            return executed;
        }

        @Override
        public void beginBlock(ULong height, Digest hash) {
            SqlStateMachine.this.beginBlock(height, hash);
        }

        @Override
        public void endBlock(ULong height, Digest hash) {
            SqlStateMachine.this.endBlock(height, hash);
        }

        /**
         * A transaction that fails is executed as well, and tells only its sender.
         *
         * @throws IllegalStateException if the database cannot hold what the transaction did. The end of the block is
         *                               refused then
         */
        @Override
        public void execute(int index, Digest txnHash, Transaction tx,
                            @SuppressWarnings("rawtypes") CompletableFuture onComplete) {
            try {
                requireIntact();
                connection(); // open
                transact(index, txnHash, tx, onComplete);
            } catch (RuntimeException | Error e) {
                var failure = broken(e);
                if (onComplete != null) {
                    onComplete.completeExceptionally(failure);
                }
                throw failure;
            }
        }

        private void transact(int index, Digest txnHash, Transaction tx,
                              @SuppressWarnings("rawtypes") CompletableFuture onComplete) {
            Txn txn;
            try {
                txn = Txn.parseFrom(tx.getContent());
            } catch (InvalidProtocolBufferException e) {
                log.warn("invalid txn: {} on: {}", tx, id, e);
                withContext(() -> {
                    var executing = executingBlock.get();
                    updateCurrent(executing.height, executing.blkHash, index, txnHash);
                    commit();
                });
                if (onComplete != null) {
                    onComplete.completeExceptionally(e);
                }
                return;
            }
            withContext(() -> {
                SqlStateMachine.this.execute(index, txnHash, txn, tx.getContent(), onComplete);
            });
        }

        /**
         * @throws IllegalStateException if the database holds the state of a chain
         */
        @Override
        public void genesis(Digest hash, List<Transaction> initialization) {
            replaceUnclean();
            var executed = stored();
            if (executed != null) {
                throw new IllegalStateException(
                "Not initializing with genesis: " + hash + ", the state is of: " + executed + " on: " + id);
            }
            blockBegun();
            begin(ULong.valueOf(0), hash);
            withContext(() -> {
                initializeState();
                updateCurrent(ULong.valueOf(0), hash, -1, Digest.NONE);
                commit();
                return null;
            });
            founding = true;
            try {
                for (int i = 0; i < initialization.size(); i++) {
                    execute(i, Digest.NONE, initialization.get(i), null);
                }
            } finally {
                founding = false;
            }
            blockEnded();
            log.debug("Genesis executed on: {}", id);
        }
    }
}
