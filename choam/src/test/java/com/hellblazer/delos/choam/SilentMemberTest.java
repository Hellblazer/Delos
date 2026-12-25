/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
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
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A committee of four with one member silent. The view does not change for the life of the test, so every epoch change
 * of the committee's consensus happens under load with the silent member never answering.
 *
 * @author hal.hildebrand
 */
public class SilentMemberTest {
    private static final int      CARDINALITY = 4;
    private static final int      PER_MEMBER  = 300;
    private static final Duration INTERVAL    = Duration.ofMillis(100);
    private static final Duration TIMEOUT     = Duration.ofSeconds(20);

    private final Map<Digest, Map<String, Integer>> applied = new ConcurrentHashMap<>();
    private       List<CHOAM>                       choams;
    private       List<Router>                      routers;
    private       ExecutorService                   executor;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<SigningMember> members = IntStream.range(0, CARDINALITY)
                                               .mapToObj(_ -> stereotomy.newIdentifier())
                                               .map(cpk -> (SigningMember) new ControlledIdentifierMember(cpk))
                                               .toList();
        var context = new StaticContext<>(origin, 0.2, members, 3);
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(5))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(5))
                                                              .setBatchInterval(Duration.ofMillis(15))
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setNumberOfEpochs(100_000)
                                                                                 .setEpochLength(33))
                                                              .build())
                               .setCheckpointBlockDelta(100_000);
        params.setFoundWithoutStore(true)
              .setFounding(Founding.among(context, params.settings(_ -> List.of()), origin.prefix(entropy.nextLong())));
        var prefix = UUID.randomUUID().toString();
        routers = members.stream()
                         .map(m -> (Router) new LocalServer(prefix, m).router(
                         ServerConnectionCache.newBuilder().setTarget(CARDINALITY), executor))
                         .toList();
        choams = IntStream.range(0, CARDINALITY).mapToObj(i -> {
            var member = members.get(i);
            var mine = applied.computeIfAbsent(member.getId(), _ -> new ConcurrentHashMap<>());
            TransactionExecutor processor = new TransactionExecutor() {
                @SuppressWarnings({ "unchecked", "rawtypes" })
                @Override
                public void execute(int index, Digest hash, Transaction t, CompletableFuture f) {
                    mine.merge(id(t), 1, Integer::sum);
                    if (f != null) {
                        f.completeAsync(Object::new, executor);
                    }
                }
            };
            params.getProducer().ethereal().setSigner(member);
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember(member)
                                                           .setCommunications(routers.get(i))
                                                           .setProcessor(processor)
                                                           .setRestorer(Parameters.RuntimeParameters.NOOP_RESTORER)
                                                           .setContext(context)
                                                           .build()));
        }).toList();
    }

    @AfterEach
    public void after() {
        if (choams != null) {
            choams.forEach(CHOAM::stop);
        }
        if (routers != null) {
            routers.forEach(r -> r.close(Duration.ofSeconds(0)));
        }
        if (executor != null) {
            executor.shutdown();
        }
    }

    @Test
    public void everyTransactionIsAppliedExactlyOnce() throws Exception {
        var submissions = run();
        var failures = failures(submissions);
        assertEquals(List.of(), failures.stream().limit(10).toList(),
                     failures.size() + " of " + submissions.size() + " transactions failed");
        for (var live : choams.subList(0, CARDINALITY - 1)) {
            var mine = applied.get(live.getId());
            // the submitter's future completes when the submitter applies; the others follow
            assertTrue(Utils.waitForCondition(10_000, 50, () -> submissions.stream()
                                                                           .allMatch(s -> mine.containsKey(s.id))),
                       "not applied on " + live.getId() + ": " + submissions.stream()
                                                                           .filter(s -> !mine.containsKey(s.id))
                                                                           .count());
            assertEquals(List.of(), submissions.stream().filter(s -> mine.get(s.id) != 1).map(s -> s.id).toList(),
                         "applied more than once on " + live.getId());
        }
    }

    @Test
    @Tag("performance")
    public void medianDecisionTimeIsUnderOneSecond() throws Exception {
        var submissions = run();
        var latencies = submissions.stream()
                                   .filter(s -> !s.result.isCompletedExceptionally())
                                   .mapToLong(s -> s.result.join())
                                   .sorted()
                                   .toArray();
        assertTrue(latencies.length > 0, "nothing was decided");
        var median = Duration.ofNanos(latencies[latencies.length / 2]);
        System.out.printf("decided %s of %s, median %s ms, p95 %s ms%n", latencies.length, submissions.size(),
                          median.toMillis(), Duration.ofNanos(latencies[(int) (latencies.length * 0.95)]).toMillis());
        assertEquals(submissions.size(), latencies.length, "transactions failed: " + failures(submissions));
        assertTrue(median.compareTo(Duration.ofSeconds(1)) < 0, "median decision: " + median);
    }

    private static List<String> failures(List<Submission> submissions) {
        return submissions.stream()
                          .filter(s -> s.result.isCompletedExceptionally())
                          .map(s -> s.id + ": " + s.result.exceptionNow())
                          .toList();
    }

    private static String id(Transaction t) {
        try {
            return ByteMessage.parseFrom(t.getContent()).getContents().toStringUtf8();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Start the committee, silence the last member, submit through the other three and wait for every submission to be
     * answered. The value of a submission's future is the nanoseconds it took.
     */
    private List<Submission> run() throws Exception {
        routers.forEach(Router::start);
        choams.forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(60_000, 100, () -> choams.stream().allMatch(CHOAM::active)),
                   "committee did not become active");
        var live = choams.subList(0, CARDINALITY - 1);
        choams.getLast().stop();

        var submissions = new ArrayList<Submission>();
        for (int i = 0; i < PER_MEMBER; i++) {
            for (int m = 0; m < live.size(); m++) {
                var name = "tx-" + m + "-" + i;
                var message = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8(name)).build();
                var start = System.nanoTime();
                CompletableFuture<Object> answer = live.get(m).getSession().submit(message, TIMEOUT);
                submissions.add(new Submission(name, answer.thenApply(_ -> System.nanoTime() - start)));
            }
            Thread.sleep(INTERVAL); // the pace of the load
        }
        try {
            CompletableFuture.allOf(submissions.stream().map(s -> s.result).toArray(CompletableFuture[]::new))
                             .get(TIMEOUT.plusSeconds(10).toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            // each failure is reported by the caller
        }
        return submissions;
    }

    private record Submission(String id, CompletableFuture<Long> result) {
    }
}
