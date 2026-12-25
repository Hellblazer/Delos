/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.engine;

import org.h2.api.ErrorCode;
import org.h2.api.JavaObjectSerializer;
import org.h2.command.CommandContainer;
import org.h2.command.CommandInterface;
import org.h2.jdbc.meta.DatabaseMeta;
import org.h2.message.DbException;
import org.h2.message.Trace;
import org.h2.schema.Schema;
import org.h2.store.DataHandler;
import org.h2.util.NetworkConnectionInfo;
import org.h2.util.TimeZoneProvider;
import org.h2.value.ValueLob;
import org.h2.value.ValueTimestampTimeZone;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The H2 session under {@code SqlStateMachine.newConnection()}: a part of this patched H2 because only a class of
 * this package can be a {@link Session}.
 * <p>
 * It is a session of its own, so it reads committed data and holds no transaction that the replica would wait on, and
 * its user holds SELECT on each schema and nothing else, so H2 itself refuses every change to a table or a schema, on
 * whatever path it is made, including from inside a function.
 * <p>
 * H2's rights do not cover COMMIT or local temporary tables, so this class refuses statements of those kinds; nor
 * advancing a sequence, which {@link SessionLocal#getNextValueFor} refuses for this session; nor locking rows, as SELECT
 * ... FOR UPDATE does, which {@link SessionLocal#checkCanLock} refuses.
 *
 * @author hal.hildebrand
 */
public class ReadOnlySession extends Session {
    private static final AtomicInteger IDS  = new AtomicInteger(1_000_000_000);
    private static final String        USER = "DELOS_READER";

    private final SessionLocal delegate;
    private final Set<Schema>  granted = new HashSet<>();
    private final User         user;

    private ReadOnlySession(SessionLocal delegate, User user) {
        this.delegate = delegate;
        this.user = user;
    }

    /** Answer a read only session on the writer's database, resolving unqualified names as the writer does now */
    public static ReadOnlySession open(SessionLocal writer) {
        var database = writer.getDatabase();
        // neither the user nor its rights are added to the database, so they are not part of the replicated state
        var user = new User(database, 0, USER, false);
        var session = new SessionLocal(database, user, IDS.getAndIncrement());
        session.setReadOnly();
        session.setServices(writer.getServices());
        session.setCurrentSchemaName(writer.getCurrentSchemaName());
        session.setSchemaSearchPath(writer.getSchemaSearchPath());
        return new ReadOnlySession(session, user);
    }

    @Override
    public ValueLob addTemporaryLob(ValueLob v) {
        return delegate.addTemporaryLob(v);
    }

    @Override
    public void cancel() {
        delegate.cancel();
    }

    @Override
    public void close() {
        delegate.close();
    }

    @Override
    public ValueTimestampTimeZone currentTimestamp() {
        return delegate.currentTimestamp();
    }

    @Override
    public TimeZoneProvider currentTimeZone() {
        return delegate.currentTimeZone();
    }

    @Override
    public boolean getAutoCommit() {
        return delegate.getAutoCommit();
    }

    @Override
    public ArrayList<String> getClusterServers() {
        return delegate.getClusterServers();
    }

    @Override
    public String getCurrentSchemaName() {
        return delegate.getCurrentSchemaName();
    }

    @Override
    public DataHandler getDataHandler() {
        return delegate.getDataHandler();
    }

    @Override
    public DatabaseMeta getDatabaseMeta() {
        return delegate.getDatabaseMeta();
    }

    @Override
    public DynamicSettings getDynamicSettings() {
        return delegate.getDynamicSettings();
    }

    @Override
    public IsolationLevel getIsolationLevel() {
        return delegate.getIsolationLevel();
    }

    @Override
    public JavaObjectSerializer getJavaObjectSerializer() {
        return delegate.getJavaObjectSerializer();
    }

    @Override
    public Mode getMode() {
        return delegate.getMode();
    }

    @Override
    public StaticSettings getStaticSettings() {
        return delegate.getStaticSettings();
    }

    @Override
    public Trace getTrace() {
        return delegate.getTrace();
    }

    @Override
    public boolean hasPendingTransaction() {
        return delegate.hasPendingTransaction();
    }

    @Override
    public boolean isClosed() {
        return delegate.isClosed();
    }

    @Override
    public boolean isOldInformationSchema() {
        return delegate.isOldInformationSchema();
    }

    @Override
    public boolean isRemote() {
        return delegate.isRemote();
    }

    @Override
    public CommandInterface prepareCommand(String sql, int fetchSize) {
        delegate.lock();
        try {
            grantSelect();
            var command = delegate.prepareCommand(sql, fetchSize);
            // a list of statements is not a CommandContainer
            if (!(command instanceof CommandContainer statement) || !reads(statement)) {
                throw DbException.get(ErrorCode.DATABASE_IS_READ_ONLY);
            }
            return command;
        } finally {
            delegate.unlock();
        }
    }

    /** The session stays in autocommit: a reader never holds a transaction open */
    @Override
    public void setAutoCommit(boolean autoCommit) {
    }

    @Override
    public void setCurrentSchemaName(String schema) {
        delegate.setCurrentSchemaName(schema);
    }

    @Override
    public void setIsolationLevel(IsolationLevel isolationLevel) {
        delegate.setIsolationLevel(isolationLevel);
    }

    @Override
    public void setNetworkConnectionInfo(NetworkConnectionInfo networkConnectionInfo) {
        delegate.setNetworkConnectionInfo(networkConnectionInfo);
    }

    @Override
    public boolean zeroBasedEnums() {
        return delegate.zeroBasedEnums();
    }

    private void grantSelect() {
        var database = delegate.getDatabase();
        for (var schema : database.getAllSchemas()) {
            if (granted.add(schema)) {
                user.grantRight(schema, new Right(database, 0, user, Right.SELECT, schema));
            }
        }
    }

    /** Answer whether a statement of this kind may run; what it may then touch is H2's to decide, by the user's rights */
    private boolean reads(CommandContainer statement) {
        return switch (statement.getCommandType()) {
            // not read only by H2's reckoning when they call a function that is not declared deterministic
            case CommandInterface.SELECT, CommandInterface.CALL -> true;
            // session settings, and the JDBC connection's own rollback
            case CommandInterface.SET, CommandInterface.ROLLBACK, CommandInterface.ROLLBACK_TO_SAVEPOINT,
                 CommandInterface.SAVEPOINT -> true;
            default -> statement.isReadOnly();
        };
    }
}
