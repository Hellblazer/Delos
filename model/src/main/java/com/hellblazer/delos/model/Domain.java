/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.google.protobuf.Message;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Join;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.delphinius.Oracle;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.model.delphinius.ShardedOracle;
import com.hellblazer.delos.state.Mutator;
import com.hellblazer.delos.state.SqlStateMachine;
import com.hellblazer.delos.state.proto.Migration;
import com.hellblazer.delos.state.proto.Txn;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.KERL.EventWithAttachments;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.Attachment;
import com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachments;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.JDBCType;
import java.time.Duration;
import java.util.*;

import static com.hellblazer.delos.cryptography.QualifiedBase64.qb64;
import static java.nio.file.Path.of;

/**
 * An abstract sharded domain, top level, or subdomain. A domain minimally consists of a managed KERL, ReBAC Oracle and
 * the defined membership
 *
 * @author hal.hildebrand
 */
abstract public class Domain {

    private static final Logger   log           = LoggerFactory.getLogger(Domain.class);
    static final         Duration STOP_PATIENCE = Duration.ofSeconds(30);

    /** Workers may still own resources. Retain the domain and retry stop after they finish. */
    public static final class IncompleteShutdownException extends IllegalStateException {
        public IncompleteShutdownException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * DataSource wrapper for SqlStateMachine that ensures connection reuse.
     * This prevents schema visibility issues with H2 in-memory databases.
     */
    private static class SqlStateMachineDataSource implements DataSource {
        private final SqlStateMachine sqlStateMachine;

        SqlStateMachineDataSource(SqlStateMachine sqlStateMachine) {
            this.sqlStateMachine = sqlStateMachine;
        }

        @Override
        public Connection getConnection() {
            return sqlStateMachine.newConnection();
        }

        @Override
        public Connection getConnection(String username, String password) {
            return getConnection();
        }

        @Override
        public java.io.PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(java.io.PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public java.util.logging.Logger getParentLogger() {
            return java.util.logging.Logger.getLogger("Domain");
        }

        @Override
        public <T> T unwrap(Class<T> iface) {
            return null;
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }

    protected final CHOAM                      choam;
    protected final ControlledIdentifierMember member;
    protected final Mutator                    mutator;
    protected final Oracle                     oracle;
    protected final Parameters                 params;
    protected final SqlStateMachine            sqlStateMachine;
    protected final DataSource                 connectionPool;

    public Domain(ControlledIdentifierMember member, Parameters.Builder params, String dbURL, Path checkpointBaseDir,
                  RuntimeParameters.Builder runtime) {
        var paramsClone = params.clone();
        var runtimeClone = runtime.clone();
        this.member = member;
        var dir = checkpointBaseDir.toFile();
        if (!dir.exists()) {
            if (!dir.mkdirs()) {
                throw new IllegalArgumentException("Cannot create checkpoint base directory: " + checkpointBaseDir);
            }
        }
        if (!dir.isDirectory()) {
            throw new IllegalArgumentException("Must be a directory: " + checkpointBaseDir);
        }
        var checkpointDir = new File(dir, qb64(member.getIdentifier().getDigest()));
        sqlStateMachine = new SqlStateMachine(member.getId(), runtimeClone.getContext().getId(), dbURL,
                                              new Properties(), checkpointDir);

        paramsClone.getProducer().ethereal().setSigner(member);
        this.params = paramsClone.build(runtimeClone.setCheckpointer(sqlStateMachine.getCheckpointer())
                                                    .setProcessor(sqlStateMachine.getExecutor())
                                                    .setMember(member)
                                                    .setRestorer(sqlStateMachine.getBootstrapper())
                                                    .setKerl(this::kerl)
                                                    .setGenesisData(this::genesisOf)
                                                    .build());
        choam = new CHOAM(this.params);
        mutator = sqlStateMachine.getMutator(choam.getSession());

        // Thread-safe DataSource for Oracle read operations
        // Uses SqlStateMachine's connection supplier to ensure schema visibility
        this.connectionPool = new SqlStateMachineDataSource(sqlStateMachine);

        this.oracle = new ShardedOracle(connectionPool, mutator, params.getSubmitTimeout(),
                                        this::getCurrentBlockHeight);
        log.info("Domain: {} member: {} db URL: {} checkpoint base dir: {}", this.params.context().getId(),
                 member.getId(), dbURL, checkpointBaseDir);
    }

    public static Txn boostrapMigration() {
        Map<Path, URL> resources = new HashMap<>();
        resources.put(of("/initialize.xml"), res("/initialize.xml"));
        resources.put(of("/stereotomy/initialize.xml"), res("/stereotomy/initialize.xml"));
        resources.put(of("/stereotomy/stereotomy.xml"), res("/stereotomy/stereotomy.xml"));
        resources.put(of("/stereotomy/uni-kerl.xml"), res("/stereotomy/uni-kerl.xml"));
        resources.put(of("/delphinius/initialize.xml"), res("/delphinius/initialize.xml"));
        resources.put(of("/delphinius/delphinius.xml"), res("/delphinius/delphinius.xml"));
        resources.put(of("/delphinius/delphinius-functions.xml"), res("/delphinius/delphinius-functions.xml"));
        resources.put(of("/model/model.xml"), res("/model/model.xml"));

        return Txn.newBuilder()
                  .setMigration(
                  Migration.newBuilder().setUpdate(Mutator.changeLog(resources, "/initialize.xml")).build())
                  .build();
    }

    public static Path tempDirOf(ControlledIdentifier<SelfAddressingIdentifier> id) {
        Path dir;
        try {
            dir = Files.createTempDirectory(qb64(id.getDigest()));
        } catch (IOException e) {
            throw new IllegalStateException("Unable to create temporary directory", e);
        }
        dir.toFile().deleteOnExit();
        return dir;
    }

    private static URL res(String resource) {
        return Domain.class.getResource(resource);
    }

    private static Transaction transactionOf(Message message, SignatureAlgorithm signatureAlgorithm,
                                             DigestAlgorithm digestAlgorithm) {
        ByteBuffer buff = ByteBuffer.allocate(4);
        buff.putInt(0);
        buff.flip();
        var signer = new Signer.MockSigner(signatureAlgorithm, ULong.MIN);
        var digeste = digestAlgorithm.getOrigin().toDigeste();
        var sig = signer.sign(digeste.toByteString().asReadOnlyByteBuffer(), buff,
                              message.toByteString().asReadOnlyByteBuffer());
        return Transaction.newBuilder()
                          .setSource(digeste)
                          .setContent(message.toByteString())
                          .setSignature(sig.toSig())
                          .build();
    }

    public boolean active() {
        return choam.active();
    }

    public Context<Member> getContext() {
        return choam.context();
    }

    /**
     * @return the RBAC Oracle
     */
    public Oracle getDelphi() {
        return oracle;
    }

    /**
     * @return the Identifier of the receiver
     */
    public Identifier getIdentifier() {
        return member.getIdentifier().getIdentifier();
    }

    public ControlledIdentifierMember getMember() {
        return member;
    }

    public String logState() {
        return choam.logState();
    }

    public void start() {
        choam.start();
    }

    /**
     * Stop the domain, wait until none of its threads is at work, and close its block store and its database. Stopping is
     * final. A database that is not closed is taken, when it is opened
     * again, to be that of a member that was killed, and its chain is executed again.
     *
     * @throws IncompleteShutdownException if the wait times out or is interrupted. The database stays open in that
     *                                     case. Call stop again to finish closing it.
     */
    public void stop() {
        boolean terminated;
        try {
            terminated = choam.close(stopPatience());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IncompleteShutdownException("Interrupted waiting for CHOAM to stop on: " + member.getId(), e);
        } catch (RuntimeException | Error e) {
            closeResources();
            throw e;
        }
        if (!terminated) {
            throw new IncompleteShutdownException("Timed out waiting for CHOAM to stop on: " + member.getId(), null);
        }
        closeResources();
    }

    Duration stopPatience() {
        return STOP_PATIENCE;
    }

    void closeResources() {
        sqlStateMachine.close();
    }

    @Override
    public String toString() {
        return getClass().getSimpleName() + "[" + getIdentifier() + "]";
    }

    protected Transaction migrations() {
        return null;
    }

    protected Transaction transactionOf(Message message) {
        var signatureAlgorithm = params.viewSigAlgorithm();
        var digestAlgorithm = params.digestAlgorithm();
        return transactionOf(message, signatureAlgorithm, digestAlgorithm);
    }

    /**
     * The digest of the settings and of the genesis data of a domain, for the
     * {@link com.hellblazer.delos.choam.Founding} of its group
     *
     * @param params     as the domain is given them
     * @param migrations what {@link #migrations()} of the domain returns, or null
     */
    public static Digest settings(Parameters.Builder params, Transaction migrations) {
        return params.settings(
        _ -> schemas(migrations, params.getViewSigAlgorithm(), params.getDigestAlgorithm()));
    }

    // What the genesis of every group has, whoever its founders are
    private static List<Transaction> schemas(Transaction migrations, SignatureAlgorithm signatureAlgorithm,
                                             DigestAlgorithm digestAlgorithm) {
        List<Transaction> transactions = new ArrayList<>();
        // Schemas
        transactions.add(transactionOf(boostrapMigration(), signatureAlgorithm, digestAlgorithm));
        // A new group has idempotency keys from the start; an existing one enables them with the same transaction
        transactions.add(
        transactionOf(Txn.newBuilder().setIdempotency(Mutator.idempotencyConfig(0)).build(), signatureAlgorithm,
                      digestAlgorithm));
        if (migrations != null) {
            // additional SQL migrations
            transactions.add(migrations);
        }
        return transactions;
    }

    // Provide the list of transactions establishing the unified KERL of the group
    private List<Transaction> genesisOf(Map<Digest, Join> founders) {
        log.info("Genesis joins: {} on: {}", founders.keySet().stream().sorted().toList(), params.member().getId());
        var transactions = schemas(migrations(), params.viewSigAlgorithm(), params.digestAlgorithm());
        founders.keySet().stream().sorted()
              .map(e -> manifest(e, founders.get(e).getKerl(), mutator, params.digestAlgorithm()))
              .filter(Objects::nonNull)
              .flatMap(Collection::stream)
              .map(this::transactionOf)
              .forEach(transactions::add);
        return transactions;
    }

    // Answer the KERL of this node
    private KERL_ kerl() {
        List<EventWithAttachments> kerl;
        kerl = member.getIdentifier().getKerl();
        if (kerl == null) {
            return KERL_.getDefaultInstance();
        }
        var b = KERL_.newBuilder();
        kerl.stream().map(EventWithAttachments::toKeyEvente).forEach(b::addEvents);
        return b.build();
    }

    // The transactions that instantiate the KERL of this Join, or null if there is an event in it that cannot be read, or
    // one of another identifier than the founder's. Every founder has the same Join and so leaves out the same.
    static List<Txn> manifest(Digest founder, KERL_ kerl, Mutator mutator, DigestAlgorithm digestAlgorithm) {
        try {
            for (var ke : kerl.getEventsList()) {
                var event = eventOf(ke);
                if (event != null && !(event.getIdentifier() instanceof SelfAddressingIdentifier identifier
                && identifier.getDigest().equals(founder))) {
                    log.warn("The KERL of founder: {} has an event of: {}, the genesis is without it", founder,
                             event.getIdentifier());
                    return null;
                }
            }
            return kerl.getEventsList().stream().map(ke -> appendTransaction(ke, mutator, digestAlgorithm)).toList();
        } catch (RuntimeException | AssertionError e) {
            log.warn("The KERL of founder: {} cannot be read, the genesis is without it", founder, e);
            return null;
        }
    }

    private static KeyEvent eventOf(KeyEventWithAttachments ke) {
        return switch (ke.getEventCase()) {
            case EVENT_NOT_SET -> null;
            case INCEPTION -> ProtobufEventFactory.toKeyEvent(ke.getInception());
            case INTERACTION -> ProtobufEventFactory.toKeyEvent(ke.getInteraction());
            case ROTATION -> ProtobufEventFactory.toKeyEvent(ke.getRotation());
        };
    }

    // The transaction that puts one event of a joining member's KERL, and its attachments, into the replicated KERL
    static Txn appendTransaction(KeyEventWithAttachments ke, Mutator mutator, DigestAlgorithm digestAlgorithm) {
        var event = eventOf(ke);
        var batch = mutator.batch();
        batch.execute(
        mutator.call("{ ? = call stereotomy.append(?, ?, ?) }", Collections.singletonList(JDBCType.BINARY),
                     event.getBytes(), event.getIlk(), digestAlgorithm.digestCode()));
        if (!ke.getAttachment().equals(Attachment.getDefaultInstance())) {
            var attach = AttachmentEvent.newBuilder()
                                        .setCoordinates(event.getCoordinates().toEventCoords())
                                        .setAttachment(ke.getAttachment())
                                        .build();
            batch.execute(
            mutator.call("{ ? = call stereotomy.appendAttachments(?) }", Collections.singletonList(JDBCType.BINARY),
                         (Object) new byte[][] { attach.toByteArray() }));
        }
        return Txn.newBuilder().setBatched(batch.build()).build();
    }

    /**
     * @return the height of the current block, or zero when this domain has not yet applied a block
     */
    private ULong getCurrentBlockHeight() {
        var currentBlock = sqlStateMachine.getCurrentBlock();
        return currentBlock == null ? ULong.MIN : currentBlock.height();
    }
}
