/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.Constants;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.BlockCertifierGrpc;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.messaging.proto.RBCGrpc;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.qb64;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A group whose members rest while there is nothing to order. The slowest pace is a minute, much more than a transaction
 * may take here, so what goes on in this does so because there is something to order, or a committee to be replaced.
 *
 * @author hal.hildebrand
 */
@Timeout(300)
public class RestingGroupTest {
    private static final Set<String> BROADCAST = Set.of(RBCGrpc.getGossipMethod().getFullMethodName(),
                                                        RBCGrpc.getUpdateMethod().getFullMethodName());
    private static final String      CERTIFY   = BlockCertifierGrpc.getCertifyMethod().getFullMethodName();
    private static final int         VIEWS     = 3;

    private Map<Digest, CHOAM>                         choams;
    private Map<Digest, ConcurrentLinkedQueue<Digest>> executed;
    private ExecutorService                            executor;
    private Function<Digest, List<ServerInterceptor>>  interceptors = _ -> List.of();
    private int                                        mostInAUnit  = 10_000;
    private Map<Digest, Router>                        routers;
    private ScheduledExecutorService                   scheduler;

    @AfterEach
    public void after() {
        if (routers != null) {
            routers.values().forEach(e -> e.close(Duration.ofSeconds(0)));
        }
        if (choams != null) {
            choams.values().forEach(CHOAM::stop);
        }
        scheduler.shutdown();
        executor.shutdown();
        FeatureFlagManager.getInstance().resetAll();
    }

    private void group(int cardinality) throws Exception {
        scheduler = Executors.newScheduledThreadPool(10, Thread.ofVirtual().factory());
        executor = Executors.newVirtualThreadPerTaskExecutor();
        executed = new ConcurrentHashMap<>();
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, cardinality)
                               .mapToObj(i -> stereotomy.newIdentifier())
                               .map(ControlledIdentifierMember::new)
                               .map(SigningMember.class::cast)
                               .toList();
        var context = new StaticContext<>(origin, members, (short) cardinality, 3, 0.99999, 0.2, cardinality);
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(10))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(10))
                                                              .setBatchInterval(Duration.ofMillis(50))
                                                              .setMaxBatchCount(mostInAUnit)
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setNumberOfEpochs(2)
                                                                                 .setEpochLength(11)
                                                                                 .setSlowestPace(
                                                                                 Duration.ofMinutes(1)))
                                                              .build());
        params.setFoundWithoutStore(true)
              .setFounding(Founders.among(context, params.settings(_ -> List.of()), origin.prefix(entropy.nextLong())));
        var prefix = UUID.randomUUID().toString();
        routers = members.stream()
                         .collect(Collectors.toMap(SigningMember::getId, m -> new LocalServer(prefix, m).router(
                         ServerConnectionCache.newBuilder().setTarget(cardinality), RouterImpl::defaultServerLimit, null,
                         interceptors.apply(m.getId()), null, executor)));
        choams = members.stream().collect(Collectors.toMap(SigningMember::getId, m -> {
            var hashes = new ConcurrentLinkedQueue<Digest>();
            executed.put(m.getId(), hashes);
            params.getProducer().ethereal().setSigner(m);
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember(m)
                                                           .setCommunications(routers.get(m.getId()))
                                                           .setProcessor(recorder(hashes))
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .setContext(context)
                                                           .build()));
        }));
    }

    /** Over the end of a committee, of which two epochs have to pass once the next is chosen, and with pauses */
    @ParameterizedTest(name = "members: {0}")
    @ValueSource(ints = { 4, 7 })
    public void eachTransactionIsExecutedInTime(int cardinality) throws Exception {
        start(cardinality);
        executeOverViews(List.copyOf(choams.values()));
    }

    /** The others have to go on without it, also into a committee that it is chosen for */
    @Test
    public void oneThatHaltsIsNotWaitedFor() throws Exception {
        start(4);
        halt();
        executeOverViews(List.copyOf(choams.values()));
    }

    /**
     * One of the next committee does not answer, and for its key the others wait for some epochs, in which they have
     * nothing to say. No transaction is taken before that, and at the slowest pace it would take many minutes
     */
    @RepeatedTest(3)
    public void theNextCommitteeIsChosenWithoutTransactions() throws Exception {
        start(4);
        halt();
        // the checkpoint of the view is at height 1, and the committee of the next one in the block after it
        assertTrue(Utils.waitForCondition(20_000, 20, () -> choams.values()
                                                                  .stream()
                                                                  .allMatch(c -> c.currentHeight() != null
                                                                  && c.currentHeight().longValue() >= 2)),
                   () -> "not chosen, heights: " + choams.values().stream().map(CHOAM::currentHeight).toList());
    }

    /** No signature on a block arrives, so each has to be asked for, also at the end of a view */
    @Test
    public void lostSignaturesAreAskedFor() throws Exception {
        var lost = new AtomicInteger();
        interceptors = _ -> List.of(losing((method, _) -> method.equals(CERTIFY), lost));
        start(4);
        executeOverViews(List.copyOf(choams.values()));
        assertTrue(lost.get() > 0);
    }

    /**
     * One gets no signature and no block that is broadcast, from when all are active: also not the last ones of a view, whose
     * committee is gone soon after. It gets all by asking
     */
    @Test
    public void oneThatGetsNeitherSignaturesNorBlocksAsksForThem() throws Exception {
        var lost = new AtomicInteger();
        var losing = new AtomicReference<Digest>();
        interceptors = m -> List.of(losing((method, from) -> {
            var one = losing.get();
            return one != null && (m.equals(one) ? method.equals(CERTIFY) || BROADCAST.contains(method)
                                                 : from.equals(qb64(one)) && BROADCAST.contains(method));
        }, lost));
        start(4);
        losing.set(choams.keySet().iterator().next());
        executeOverViews(List.copyOf(choams.values()));
        assertTrue(lost.get() > 0);
    }

    /** At all points of an epoch, those where its last units have no room for more included */
    @Test
    public void executesInTimeAfterPausesOfAllLengths() throws Exception {
        start(4);
        var slowest = 0L;
        var from = List.copyOf(choams.values());
        // One at a time: others would give a member something to say
        for (int i = 0; i < 200; i++) {
            Thread.sleep(i * 7L % 53);
            var began = System.nanoTime();
            submit(from.get(i % from.size()).getSession(), i);
            slowest = Math.max(slowest, (System.nanoTime() - began) / 1_000_000);
        }
        assertTrue(slowest < 20_000, "waited for the slowest pace, ms: " + slowest);
    }

    /**
     * The units of an epoch have room for a few, so most of these are refused, also the last ones of a member that then has
     * nothing else to say
     */
    @Test
    public void whatIsRefusedIsExecutedInTime() throws Exception {
        var refused = new AtomicInteger();
        var logger = (Logger) LoggerFactory.getLogger(Session.class);
        var level = logger.getLevel();
        var counter = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getFormattedMessage().contains("BUFFER_FULL")) {
                    refused.incrementAndGet();
                }
            }
        };
        counter.start();
        mostInAUnit = 1;
        start(4);
        logger.setLevel(Level.TRACE);
        logger.addAppender(counter);
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            var from = List.copyOf(choams.values());
            for (int burst = 0; burst < 5; burst++) {
                var began = System.nanoTime();
                var waits = new ArrayList<Future<?>>();
                for (int i = 0; i < 80; i++) {
                    var id = burst * 1_000 + i;
                    waits.add(clients.submit(() -> {
                        submit(from.get(id % from.size()).getSession(), id);
                        return null;
                    }));
                }
                for (var wait : waits) {
                    wait.get();
                }
                var took = (System.nanoTime() - began) / 1_000_000;
                assertTrue(took < 20_000, "waited for the slowest pace, ms: " + took);
            }
        } finally {
            logger.detachAppender(counter);
            logger.setLevel(level);
        }
        assertTrue(refused.get() > 0, "none was refused");
    }

    /** Refuses the calls, as if they were lost. The test is given the method and who calls */
    private static ServerInterceptor losing(BiPredicate<String, String> isLost, AtomicInteger lost) {
        return new ServerInterceptor() {
            @Override
            public <Q, A> ServerCall.Listener<Q> interceptCall(ServerCall<Q, A> call, Metadata headers,
                                                               ServerCallHandler<Q, A> next) {
                if (!isLost.test(call.getMethodDescriptor().getFullMethodName(),
                                 headers.get(Constants.METADATA_CLIENT_ID_KEY))) {
                    return next.startCall(call, headers);
                }
                lost.incrementAndGet();
                call.close(Status.UNAVAILABLE, new Metadata());
                return new ServerCall.Listener<>() {
                };
            }
        };
    }

    private void start(int cardinality) throws Exception {
        group(cardinality);
        routers.values().forEach(Router::start);
        choams.values().forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(30_000, 20, () -> choams.values().stream().allMatch(CHOAM::active)),
                   () -> "not active, heights: " + choams.values().stream().map(CHOAM::currentHeight).toList());
    }

    private void halt() {
        var halted = choams.keySet().iterator().next();
        routers.remove(halted).close(Duration.ofSeconds(0));
        choams.remove(halted).stop();
        executed.remove(halted);
    }

    private void executeOverViews(List<CHOAM> from) throws Exception {
        var views = new HashSet<Digest>();
        var slowest = 0L;
        var submitted = 0;
        while (views.size() < VIEWS) {
            assertTrue(submitted < 200, "the committee stays: " + views);
            var start = System.nanoTime();
            submit(from.get(submitted % from.size()).getSession(), submitted++);
            slowest = Math.max(slowest, System.nanoTime() - start);
            views.add(from.getFirst().getViewId());
            Thread.sleep(submitted % 3 * 200);
        }
        assertTrue(slowest < TimeUnit.SECONDS.toNanos(20), "waited for the slowest pace, ms: " + slowest / 1_000_000);

        final var least = submitted;
        assertTrue(Utils.waitForCondition(20_000, 20, () -> {
            var counts = executed.values().stream().map(ConcurrentLinkedQueue::size).distinct().toList();
            return counts.size() == 1 && counts.getFirst() >= least;
        }), () -> "executed: " + executed.values().stream().map(ConcurrentLinkedQueue::size).toList());
        assertEquals(1, executed.values().stream().map(List::copyOf).distinct().count(), "in another order");
    }

    private TransactionExecutor recorder(ConcurrentLinkedQueue<Digest> hashes) {
        return new TransactionExecutor() {
            @SuppressWarnings({ "unchecked", "rawtypes" })
            @Override
            public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
                hashes.add(hash);
                if (onComplete != null) {
                    onComplete.completeAsync(Object::new, executor);
                }
            }
        };
    }

    /** Submits a transaction until it is executed */
    private void submit(Session session, int i) throws Exception {
        var transaction = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("transaction: " + i)).build();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (true) {
            try {
                session.submit(transaction, Duration.ofSeconds(20)).get(30, TimeUnit.SECONDS);
                return;
            } catch (ExecutionException | CancellationException e) {
                if (System.nanoTime() > deadline) {
                    throw e;
                }
            }
        }
    }
}
