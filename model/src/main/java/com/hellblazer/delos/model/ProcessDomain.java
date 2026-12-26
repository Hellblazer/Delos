/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.Builder;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.cert.CertificateWithPrivateKey;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.KnownKeys;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.services.grpc.StereotomyMetrics;
import com.hellblazer.delos.thoth.KerlDHT;
import com.hellblazer.delos.thoth.PooledLogs;
import org.h2.jdbcx.JdbcConnectionPool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * The logical domain of the current "Process" - OS and Simulation defined, 'natch.
 * <p>
 * The ProcessDomain represents a member node in the top level domain and represents the top level container model for
 * the distributed system. The DynamicContext of this domain is the foundational fireflies membership domain for the
 * group id.
 *
 * @author hal.hildebrand
 */
public class ProcessDomain extends Domain {
    private final static Logger log = LoggerFactory.getLogger(ProcessDomain.class);

    protected final KerlDHT                             dht;
    protected final View                                foundation;
    private final   EventValidation.DelegatedValidation validations;
    private final   KnownKeys                           verifiers;
    private final   ProcessDomainParameters             parameters;
    private final   JdbcConnectionPool                  connectionPool;
    private final   JdbcConnectionPool                  keysPool;
    private final   List<BiConsumer<Context, Digest>>   lifecycleListeners = new CopyOnWriteArrayList<>();
    private final   Consumer<ViewChange>                listener           = listener();

    private volatile boolean stopped;

    public ProcessDomain(Digest group, ControlledIdentifierMember member, ProcessDomainParameters pdParams,
                         Builder builder, Parameters.RuntimeParameters.Builder runtime, String endpoint,
                         com.hellblazer.delos.fireflies.Parameters.Builder ff, StereotomyMetrics stereotomyMetrics) {
        super(member, builder, pdParams.dbURL, pdParams.checkpointBaseDir, runtime);
        parameters = pdParams;
        var b = DynamicContext.<Participant>newBuilder();
        b.setBias(parameters.dhtBias).setpByz(parameters.dhtPbyz).setId(group);
        var base = b.build();
        this.connectionPool = JdbcConnectionPool.create(parameters.dhtDbUrl, "", "");
        this.connectionPool.setMaxConnections(parameters.jdbcMaxConnections());
        dht = new KerlDHT(parameters.dhtOpsFrequency, params.context(), member, this.connectionPool,
                          params.digestAlgorithm(), params.communications(), parameters.dhtOperationsTimeout,
                          parameters.dhtFpr, stereotomyMetrics);
        validations = new EventValidation.DelegatedValidation(EventValidation.NONE);
        this.keysPool = JdbcConnectionPool.create(parameters.keysDbUrl, "", "");
        this.keysPool.setMaxConnections(parameters.jdbcMaxConnections());
        verifiers = new KnownKeys(PooledLogs.open(keysPool, params.digestAlgorithm()),
                                  dht.firstSight(parameters.dhtEventValidTO));
        this.foundation = new View(base, getMember(), endpoint, validations, verifiers, params.communications(),
                                   ff.build(), DigestAlgorithm.DEFAULT, null);
        foundation.register("ProcessDomain[%s]".formatted(member.getId()), listener);
    }

    public KerlDHT getDht() {
        return dht;
    }

    public View getFoundation() {
        return foundation;
    }

    /**
     * The keys of the members, as this node knows them. Connections have to go by the same ones, but the router is there
     * before the domain. So give the server of the router a {@link Verifiers.DelegatedVerifiers}, and set its delegate to
     * these before the router is started.
     */
    public Verifiers getVerifiers() {
        return verifiers;
    }

    public CertificateWithPrivateKey provision(Duration duration, SignatureAlgorithm signatureAlgorithm) {
        return member.getIdentifier().provision(Instant.now(), duration, signatureAlgorithm);
    }

    public void setAniValidations() {
        validations.setDelegate(dht.getAni().eventValidation(parameters.dhtEventValidTO));
    }

    public void setValidationsNONE() {
        validations.setDelegate(EventValidation.NONE);
    }

    /**
     * Start the domain. A domain that has been stopped cannot be started again: its View cannot, and its connection pool
     * has been disposed.
     *
     * @throws IllegalStateException if the domain has been stopped
     */
    @Override
    public void start() {
        if (stopped) {
            throw new IllegalStateException("A stopped ProcessDomain cannot be started again: " + member.getId());
        }
        startServices();
        super.start();
    }

    /**
     * Stop the domain and its View, and dispose its connection pool. Stopping is final, also for a domain that was never
     * started, unlike {@link View#stop()}: the constructor has already acquired the pool, and this releases it.
     */
    @Override
    public void stop() {
        synchronized (this) {
            stopped = true;
        }
        try {
            super.stop();
        } finally {
            foundation.deregister(listener);
            try {
                stopServices();
            } catch (RejectedExecutionException e) {

            }
        }
    }

    protected Consumer<ViewChange> listener() {
        return (viewChange) -> {
            log.info("Start view change: {} for: {} cardinality: {} on: {}", viewChange.diadem(),
                     params.context().getId(), viewChange.context().size(), params.member().getId());
            choam.rotateViewKeys(viewChange);
            // Whoever joins next is compared with what the members of this view have of it, so the DHT has to answer
            // from the first view on, which may come before the domain is started
            startDht();
            dht.nextView(viewChange);

            log.info("Finished view change: {} for: {} cardinality: {} on: {}", viewChange.diadem(),
                     params.context().getId(), viewChange.context().size(), params.member().getId());
        };
    }

    protected void startServices() {
        startDht();
    }

    private synchronized void startDht() {
        if (!stopped) {
            dht.start(parameters.kerlSpaceDuration);
        }
    }

    protected void stopServices() {
        dht.stop();
        foundation.stop();

        // Dispose connection pool to prevent JDBC connection leak
        if (connectionPool != null) {
            connectionPool.dispose();
        }
        if (keysPool != null) {
            keysPool.dispose();
        }
    }

    /**
     * @param dhtEventValidTO - how long a node asks others for the log of a member that it does not know
     * @param keysDbUrl       - the database with the key event logs of the members, as this node saw them first. To last
     *                        beyond a restart it has to be on disk. No other node and nothing else may write to it, the
     *                        database of the DHT least of all
     */
    public record ProcessDomainParameters(String dbURL, Duration dhtOperationsTimeout, String dhtDbUrl,
                                          Path checkpointBaseDir, Duration dhtOpsFrequency, double dhtFpr,
                                          Duration dhtEventValidTO, int dhtBias, Duration kerlSpaceDuration,
                                          int jdbcMaxConnections, double dhtPbyz, String keysDbUrl) {
    }
}
