/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Founding;
// example:initialize-cluster-imports
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.fireflies.Parameters; // CHOAM's Parameters is written out in full
// end:initialize-cluster-imports
import com.hellblazer.delos.choam.Session;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.SqlStateMachine;
import com.hellblazer.delos.state.proto.Txn;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The cluster examples, run against four members in this process, of docs/API_REFERENCE.md. The text between "// example:x" and "// end:x" is the document's block "x";
 * ApiReferenceSyncTest in the model module fails when the two differ
 */
public class ApiReferenceClusterExamplesTest {
    private static final Logger log = LoggerFactory.getLogger(ApiReferenceClusterExamplesTest.class);

    private record Node(SqlStateMachine state, CHOAM choam, View view) {
    }

    private static Node node(ControlledIdentifierMember member, Router router, Verifiers verifiers, File checkpointDir,
                             List<Digest> founders, Digest nonce, List<Transaction> genesis, List<View.Seed> seeds) throws Exception {
        var endpoint = "0";    // unused by a LocalServer
        var gateway = router;  // one router carries both here

        // example:initialize-cluster
        // 1. Membership: the node's View. It is started in step 3, once CHOAM listens to it
        // A View needs a bias of 3 or more: four members then have four rings and can form a committee
        DynamicContext<View.Participant> membership = DynamicContext.<View.Participant>newBuilder()
                                                                    .setBias(3)
                                                                    .setpByz(0.1)
                                                                    .setCardinality(4)
                                                                    .build();
        var view = new View(membership, member, endpoint, EventValidation.NONE, verifiers, router,
                            Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null);

        // 2. The replicated database
        var url = "jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(member.getId());
        var state = new SqlStateMachine(member.getId(), url, new Properties(), checkpointDir);

        // 3. Replication over it. CHOAM runs consensus (Ethereal) itself
        var choamParams = com.hellblazer.delos.choam.Parameters.newBuilder()
                                                               // Only as these members keep nothing, and never restart
                                                               .setFoundWithoutStore(true)
                                                               // Gossip timings for members in one process, as the tests use
                                                               .setGossipDuration(Duration.ofMillis(10))
                                                               .setProducer(ProducerParameters.newBuilder()
                                                                                              .setGossipDuration(Duration.ofMillis(10))
                                                                                              .setBatchInterval(Duration.ofMillis(15))
                                                                                              .build());
        choamParams.getProducer().ethereal().setSigner(member);
        // Who forms the first block: at least four members, the same on every node. Work this out once for a group that is to
        // last, and give every node that one: see Founding.toProto and Founding.from
        choamParams.setFounding(new Founding(founders, choamParams.settings(joins -> genesis), nonce));
        var choam = new CHOAM(choamParams.build(RuntimeParameters.newBuilder()
                                                                 .setContext(view.getContext())
                                                                 .setMember(member)
                                                                 .setCommunications(router)
                                                                 .setProcessor(state.getExecutor())
                                                                 .setRestorer(state.getBootstrapper())
                                                                 .setCheckpointer(state.getCheckpointer())
                                                                 .setGenesisData(joins -> genesis) // List<Transaction>
                                                                 .build()));

        // Register before the View starts: CHOAM learns the membership from the view changes
        view.register("choam", choam::rotateViewKeys);
        router.start();  // carries gossip and consensus
        gateway.start(); // carries join requests
        var joined = new CompletableFuture<Void>();
        view.start(joined, Duration.ofMillis(5), seeds); // empty on the first node
        joined.get(60, TimeUnit.SECONDS);

        // 4. This node has joined: start consensus. Genesis forms once enough members have joined
        choam.start();

        // When choam.active() is true the application is ready: write with a Mutator, read with state.newConnection()
        // end:initialize-cluster

        // Not part of the example. With these timings a view ends every few seconds and takes what is pending with it,
        // which the writes below, submitted without retries, would meet at random. Keep views long for this test
        choamParams.getProducer().ethereal().setNumberOfEpochs(1_000);

        return new Node(state, choam, view);
    }

    @Test
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    public void clusterExamples(@TempDir File checkpoints) throws Exception {
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, new SecureRandom());
        var network = UUID.randomUUID().toString();
        var members = new ArrayList<ControlledIdentifierMember>();
        var routers = new ArrayList<Router>();
        var identities = new ArrayList<ControlledIdentifier<SelfAddressingIdentifier>>();
        for (var i = 0; i < 4; i++) {
            ControlledIdentifier<SelfAddressingIdentifier> identity = stereotomy.newIdentifier();
            var member = new ControlledIdentifierMember(identity);
            identities.add(identity);
            members.add(member);
            routers.add(new LocalServer(network, member).router(ServerConnectionCache.newBuilder().setTarget(30)));
        }
        var founders = members.stream().map(Member::getId).toList();
        var nonce = DigestAlgorithm.DEFAULT.digest("genesis".getBytes(StandardCharsets.UTF_8));
        List<Transaction> genesis = CHOAM.toGenesisData(List.of());
        var nodes = new CopyOnWriteArrayList<Node>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            // the first node bootstraps the cluster; the others join through it
            nodes.add(node(members.getFirst(), routers.getFirst(), Verifiers.from(kerl), new File(checkpoints, "0"),
                           founders, nonce, genesis, List.of()));
            var seeds = List.of(new View.Seed(identities.getFirst().getIdentifier(), "0"));
            var joining = new ArrayList<Future<Node>>();
            for (var i = 1; i < 4; i++) {
                var index = i;
                joining.add(executor.submit(
                () -> node(members.get(index), routers.get(index), Verifiers.from(kerl),
                           new File(checkpoints, Integer.toString(index)), founders, nonce, genesis, seeds)));
            }
            for (var j : joining) {
                nodes.add(j.get(120, TimeUnit.SECONDS));
            }
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (!nodes.stream().allMatch(n -> n.choam().active())) {
                assertTrue(System.nanoTime() < deadline, "CHOAM did not become active");
                Thread.sleep(100);
            }
            examples(nodes.getFirst());
        } finally {
            nodes.forEach(n -> {
                shutdown(n.choam(), n.state());
                n.view().stop();
            });
            routers.forEach(r -> r.close(Duration.ZERO));
        }
    }

    private void examples(Node node) throws Exception {
        sqlStateMachine(node.state(), node.choam());
        session(node.choam());
        submitTransaction(node.state(), node.choam(), 3, "Eve");
        query(node.state());
        handleFailures(node.state().getMutator(node.choam().getSession()));
        context(node.view());

        assertEquals(5, userCount(node.state()));
        aFailedStatementFailsWithH2sMessage(node.state().getMutator(node.choam().getSession()));
    }

    private int userCount(SqlStateMachine state) throws SQLException {
        try (var conn = state.newConnection();
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("select count(*) from users")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    /** What "Error Handling" says about the cause of a failed statement */
    private void aFailedStatementFailsWithH2sMessage(Mutator mutator) {
        var failed = assertThrows(ExecutionException.class,
                                  () -> mutator.execute(Mutator.batch("insert into nowhere values (1)"), 0,
                                                        Duration.ofSeconds(10)).get(15, TimeUnit.SECONDS));
        // the type is not asserted: today it is a RuntimeException, and fix/sql-readonly-and-oracle-expand changes it
        assertTrue(failed.getCause().getMessage().contains("Table \"NOWHERE\" not found"),
                   failed.getCause().getMessage());
    }

    private void sqlStateMachine(SqlStateMachine state, CHOAM choam) throws Exception {
        // example:sql-state-machine
        // state and choam are built and started as in "Initialize Cluster" below
        var mutator = state.getMutator(choam.getSession());

        // No retries: neither statement is safe to run twice. A submission that times out may still commit
        mutator.execute(Mutator.batch("create table users (id int primary key, name varchar(255))"), 0, Duration.ofSeconds(10))
               .get(15, TimeUnit.SECONDS);
        var rows = mutator.batchOf("insert into users values (?, ?)", List.of(List.of(1, "Alice"), List.of(2, "Bob")));
        mutator.execute(rows, 0, Duration.ofSeconds(10)).get(15, TimeUnit.SECONDS);

        try (Connection conn = state.newConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("select id, name from users order by id")) {
            while (rs.next()) {
                System.out.println(rs.getInt(1) + ": " + rs.getString(2));
            }
        }
        // end:sql-state-machine
    }

    private void session(CHOAM choam) throws Exception {
        // example:session
        // Get the session from CHOAM
        Session session = choam.getSession();

        // Submit a transaction; Txn is com.hellblazer.delos.state.proto.Txn
        var txn = Txn.newBuilder().setBatch(Mutator.batch("insert into users values (10, 'Carol')")).build();
        CompletableFuture<int[]> result = session.submit(txn, Duration.ofSeconds(10));

        // Wait for completion
        int[] updateCounts = result.get(15, TimeUnit.SECONDS);
        // end:session

        assertArrayEquals(new int[] { 1 }, updateCounts);
    }

    private void submitTransaction(SqlStateMachine state, CHOAM choam, int id, String name) throws Exception {
        // example:submit-transaction
        var mutator = state.getMutator(choam.getSession());

        // Writes go through consensus. The future completes when this node has applied the transaction.
        // No retries: a keyed insert is not safe to run twice, and a submission that times out may still commit
        var insert = mutator.batchOf("insert into users values (?, ?)", List.of(List.of(id, name)));
        int[] updateCounts = mutator.execute(insert, 0, Duration.ofSeconds(10)).get(15, TimeUnit.SECONDS);
        // end:submit-transaction

        assertArrayEquals(new int[] { 1 }, updateCounts);
    }

    private void query(SqlStateMachine state) throws SQLException {
        // example:query
        // Reads come from the local replica, without consensus. The connection cannot write
        try (Connection conn = state.newConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("select id, name from users")) {

            while (rs.next()) {
                int id = rs.getInt(1);
                String name = rs.getString(2);
            }
        }
        // end:query
    }

    private void handleFailures(Mutator mutator) {
        // example:handle-failures
        try {
            var insert = Mutator.batch("insert into users values (20, 'Dan')");
            mutator.execute(insert, 0, Duration.ofSeconds(10)).get(15, TimeUnit.SECONDS);
        } catch (CancellationException e) {                   // first: it is an IllegalStateException
            log.warn("Cancelled: a later view, or cancelAll()", e);
        } catch (InvalidTransaction | IllegalStateException e) {
            log.warn("Not submitted", e);                       // e.g. CHOAM has no view yet
        } catch (ExecutionException e) {
            log.error("Failed", e.getCause());                  // TransactionFailed, TimeoutException or a failed statement
        } catch (TimeoutException e) {
            log.error("No result yet: it may still commit", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // end:handle-failures
    }

    private void context(View view) {
        // example:context
        // The context of a Fireflies View (built as in Pattern: Initialize Cluster)
        var context = view.getContext();

        // Cluster info
        System.out.println("Members: " + context.size() + " of " + context.cardinality());
        System.out.println("Rings: " + context.getRingCount() + ", majority: " + context.majority());

        // How many faulty rings the context tolerates
        System.out.println("Tolerance: " + context.toleranceLevel());
        // end:context
    }

    /** The end of the SqlStateMachine example */
    private void shutdown(CHOAM choam, SqlStateMachine state) {
        // example:sql-state-machine
        // Shutdown
        choam.stop();
        state.close();
        // end:sql-state-machine
    }
}
