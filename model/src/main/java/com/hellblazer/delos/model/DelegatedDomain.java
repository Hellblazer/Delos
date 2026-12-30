/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.Enclave.RoutingClientIdentity;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;
import com.hellblazer.delos.choam.Parameters.Builder;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.demesne.proto.Delegate;
import com.hellblazer.delos.demesne.proto.DelegationUpdate;
import com.hellblazer.delos.demesne.proto.SignedDelegate;
import com.hellblazer.delos.membership.ReservoirSampler;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.model.comms.Delegation;
import com.hellblazer.delos.model.comms.DelegationClient;
import com.hellblazer.delos.model.comms.DelegationServer;
import com.hellblazer.delos.model.comms.DelegationService;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KerlVerifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.hellblazer.delos.cryptography.QualifiedBase64.qb64;

/**
 * A delegated domain for multi-tenant subdomain execution with KERI-based identity delegation.
 * DelegatedDomain extends Domain directly (peer to ProcessDomain, not child) and adds delegation
 * gossip for KERI credential distribution across subdomain members.
 * <p>
 * <b>Unfinished:</b> the delegated domains of different hosts form no group, so they have no chain. Work on them has
 * stopped, see docs/known-issues.md.
 * <p>
 * <b>Architecture:</b> DelegatedDomain is spawned by ProcessContainerDomain and runs in an isolated
 * execution environment (GraalVM isolate or in-process via DemesneImpl). Communication with the
 * parent occurs via Unix domain sockets using gRPC.
 * <p>
 * <b>Identity:</b> Each DelegatedDomain receives delegated KERI credentials from its parent. The
 * gossip of ADR-0010 is meant to spread them to the members of the subdomain. It has no route to those of other hosts.
 * <p>
 * <b>Hierarchy:</b>
 * <pre>
 * Domain (abstract base)
 * ├── ProcessDomain (adds DHT, Fireflies foundation)
 * │   └── ProcessContainerDomain (adds Portal, spawn())
 * └── DelegatedDomain (adds delegation gossip) ← Peer, not child
 * </pre>
 *
 * @author hal.hildebrand
 * @see ProcessDomain
 * @see ProcessContainerDomain
 */
public class DelegatedDomain extends Domain {
    private static final String DELEGATES_MAP_TEMPLATE = "delegates-%s";
    private final static Logger log                    = LoggerFactory.getLogger(DelegatedDomain.class);

    /** One gossips with one member after the other, so each has to answer in this time */
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(5);

    /** Far more than the signatures of a delegate take */
    private static final int MAX_DELEGATION = 16 * 1024;

    private final MVMap<Digeste, SignedDelegate>      delegates;
    @SuppressWarnings("unused")
    private final Map<Digeste, Digest>                delegations = new HashMap<>();
    private final double                              fpr;
    private final Duration                            gossipInterval;
    private final KERL                                kerl;
    private final int                                 maxTransfer;
    private final AtomicBoolean                       started     = new AtomicBoolean();
    private final MVStore                             store;
    private final ScheduledExecutorService            scheduler;
    private final CountDownLatch                      stopped     = new CountDownLatch(1);
    private final CommonCommunications<Delegation, ?> comms;

    public DelegatedDomain(ControlledIdentifierMember member, Builder params, Path checkpointBaseDir,
                     RuntimeParameters.Builder runtime, int maxTransfer, Duration gossipInterval, double fpr,
                     KERL kerl) {
        this(member, params, "jdbc:h2:mem:", checkpointBaseDir, runtime, maxTransfer, gossipInterval, fpr, kerl);
    }

    public DelegatedDomain(ControlledIdentifierMember member, Builder params, RuntimeParameters.Builder runtime,
                     int maxTransfer, Duration gossipInterval, double fpr, KERL kerl) {
        this(member, params, tempDirOf(member.getIdentifier()), runtime, maxTransfer, gossipInterval, fpr, kerl);
    }

    /**
     * @param kerl - has the key states of the members, which the delegations of other members are checked with
     */
    public DelegatedDomain(ControlledIdentifierMember member, Builder prm, String dbURL, Path checkpointBaseDir,
                     RuntimeParameters.Builder runtime, int maxTransfer, Duration gossipInterval, double fpr,
                     KERL kerl) {
        super(member, prm, dbURL, checkpointBaseDir, runtime);
        this.kerl = Objects.requireNonNull(kerl, "kerl cannot be null");
        this.maxTransfer = maxTransfer;
        this.fpr = fpr;
        final var identifier = qb64(member.getId());
        store = params.mvBuilder().clone().setFileName(checkpointBaseDir.resolve(identifier).toFile()).build();
        delegates = store.openMap(DELEGATES_MAP_TEMPLATE.formatted(identifier));
        comms = params.communications()
                      .create(member, params.context().getId(), delegation(), "delegates", r -> new DelegationServer(
                      (RoutingClientIdentity) params.communications().getClientIdentityProvider(), r, null),
                              channel -> new DelegationClient(channel, CALL_TIMEOUT, null), null);
        this.gossipInterval = gossipInterval;
        var executor = new ScheduledThreadPoolExecutor(1, Thread.ofVirtual().factory());
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        scheduler = executor;
    }

    @Override
    public void start() {
        if (stopped.getCount() == 0) {
            throw new IllegalStateException("Stopped: " + this);
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        super.start();
        log.trace("Starting DelegatedDomain[{}:{}]", params.context().getId(), member.getId());
        schedule(gossipInterval);
    }

    @Override
    public void stop() {
        started.set(false);
        synchronized (stopped) {
            // The latch ends gossip even if the wait for CHOAM must be retried.
            stopped.countDown();
            if (!store.isClosed()) {
                super.stop();
            }
        }
    }

    @Override
    void closeResources() {
        try {
            super.closeResources();
        } finally {
            comms.deregister(params.context().getId());
            // Shutdown scheduler to prevent thread pool leak
            scheduler.shutdown();
            try {
                // Wait up to 5 seconds for running gossip tasks to complete
                if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Scheduler did not terminate in time, forcing shutdown on: {}", member.getId());
                    scheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                log.warn("Interrupted during scheduler shutdown on: {}", member.getId());
                scheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }

            store.close(500);
        }
    }

    private DelegationService delegation() {
        return new DelegationService() {
            @Override
            public DelegationUpdate gossip(Biff identifiers, Digest from) {
                if (!started.get()) {
                    return DelegationUpdate.getDefaultInstance();
                }

                BloomFilter<Digest> bff = BloomFilter.from(identifiers);
                var builder = DelegationUpdate.newBuilder().setHave(have());

                // Filter local delegates that peer doesn't have
                delegates.entrySet()
                         .stream()
                         .filter(e -> !bff.contains(Digest.from(e.getKey())))
                         .collect(new ReservoirSampler<>(maxTransfer))
                         .forEach(e -> builder.addUpdate(e.getValue()));

                log.trace("Gossip response with {} delegates to {} on: {}", builder.getUpdateCount(), from,
                          member.getId());
                return builder.build();
            }

            @Override
            public void update(DelegationUpdate update, Digest from) {
                if (!started.get() || update == null || update.equals(DelegationUpdate.getDefaultInstance())) {
                    return;
                }

                log.trace("Received delegation update with {} delegates from {} on: {}", update.getUpdateCount(),
                          from, member.getId());

                merge(update.getUpdateList());
            }
        };
    }

    private DelegationUpdate gossipRound(Delegation link) {
        return link.gossip(have());
    }

    private void handle(DelegationUpdate update, Delegation link, int ring) {
        if (!started.get() || link == null) {
            return;
        }
        if (update == null) {
            log.trace("no update from {} on: {}", link.getMember().getId(), member.getId());
            return;
        }
        if (update.equals(DelegationUpdate.getDefaultInstance())) {
            return;
        }
        log.trace("gossip update with {} on: {}", link.getMember().getId(), member.getId());
        link.update(update(update, DelegationUpdate.newBuilder().setRing(ring).setHave(have())).build());
    }

    private Biff have() {
        DigestBloomFilter bff = new DigestBloomFilter(Entropy.nextBitsStreamLong(), delegates.size(), fpr);
        delegates.keySet().stream().map(Digest::from).forEach(bff::add);
        return bff.toBff();
    }

    // No more than a member sends. What is refused is not in the next filter, so it is offered again
    private void merge(List<SignedDelegate> offered) {
        offered.stream()
               .limit(maxTransfer)
               .filter(DelegatedDomain::plain)
               .filter(sd -> !delegates.containsKey(sd.getDelegate().getDelegate()))
               .filter(this::verified)
               .forEach(sd -> delegates.putIfAbsent(sd.getDelegate().getDelegate(), sd));
    }

    /**
     * Whether the delegation is written in the one way there is. A digest can be written in others, with more in it than
     * is read, and each would be another key here, for the same delegate
     */
    private static boolean plain(SignedDelegate signed) {
        if (signed.getSerializedSize() > MAX_DELEGATION) {
            return false;
        }
        var delegation = signed.getDelegate();
        try {
            return signed.equals(SignedDelegate.newBuilder()
                                               .setDelegate(Delegate.newBuilder()
                                                                    .setContext(plain(delegation.getContext()))
                                                                    .setDelegator(plain(delegation.getDelegator()))
                                                                    .setDelegate(plain(delegation.getDelegate())))
                                               .setSignature(JohnHancock.from(signed.getSignature()).toSig())
                                               .build());
        } catch (RuntimeException e) {
            log.debug("Refused delegation that cannot be read", e);
            return false;
        }
    }

    private static Digeste plain(Digeste digest) {
        return Digest.from(digest).toDigeste();
    }

    /**
     * A delegation is taken when it is for this context, the delegate is a member of it and signed the delegation, and
     * the inception of the delegate names the delegator. Whether the delegator has agreed is not looked at
     */
    private boolean verified(SignedDelegate signed) {
        var delegation = signed.getDelegate();
        try {
            var id = Digest.from(delegation.getDelegate());
            if (!params.context().getId().equals(Digest.from(delegation.getContext())) || !params.context()
                                                                                                 .isMember(id)) {
                log.debug("Refused delegation of: {}, no member of this context on: {}", id, member.getId());
                return false;
            }
            var delegate = new SelfAddressingIdentifier(id);
            var state = kerl.getKeyState(delegate);
            var delegator = new SelfAddressingIdentifier(Digest.from(delegation.getDelegator()));
            if (state == null || !state.getDelegatingIdentifier().filter(delegator::equals).isPresent()) {
                log.debug("Refused delegation of: {}, not known to be from: {} on: {}", id, delegator,
                          member.getId());
                return false;
            }
            if (!new KerlVerifier<>(delegate, kerl).verify(JohnHancock.from(signed.getSignature()),
                                                           delegation.toByteString())) {
                log.debug("Refused delegation of: {}, invalid signature on: {}", id, member.getId());
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            log.debug("Refused delegation that cannot be checked on: {}", member.getId(), e);
            return false;
        }
    }

    private void oneRound(Duration duration) {
        if (!started.get()) {
            return;
        }

        try {
            var successors = params.context().successors(member.getId(), _ -> true, member);
            Collections.shuffle(successors);
            for (var i : successors) {
                try (var link = comms.connect(i.m())) {
                    if (link != null) {
                        handle(gossipRound(link), link, i.ring());
                    }
                } catch (IOException | RuntimeException e) {
                    log.debug("No gossip with: {} on: {}", i.m().getId(), member.getId(), e);
                }
                if (stopped.await(duration.toMillis(), TimeUnit.MILLISECONDS)) {
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            schedule(duration);
        }
    }

    private void schedule(Duration duration) {
        try {
            scheduler.schedule(Utils.wrapped(() -> oneRound(duration), log), duration.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.trace("Stopped, no further round on: {}", member.getId());
        }
    }

    private DelegationUpdate.Builder update(DelegationUpdate update, DelegationUpdate.Builder builder) {
        merge(update.getUpdateList());
        BloomFilter<Digest> bff = BloomFilter.from(update.getHave());
        delegates.entrySet()
                 .stream()
                 .filter(e -> !bff.contains(Digest.from(e.getKey())))
                 .collect(new ReservoirSampler<>(maxTransfer))
                 .forEach(e -> builder.addUpdate(e.getValue()));
        return builder;
    }
}
