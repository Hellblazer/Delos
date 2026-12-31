/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.MicrometerChoamMetrics;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What it costs to bring the blocks to all members, and how long that takes. Not run with the tests, as it only measures:
 * {@code -Dtest=BlockTraffic -Dn=7 -Dbytes=4096 -Dwriters=20 -Dseconds=30 -Dgossip=1000}
 */
public class BlockTraffic {

    @Test
    public void measure() throws Exception {
        var n = Integer.getInteger("n", 5);
        var bytes = Integer.getInteger("bytes", 4096);
        var writers = Integer.getInteger("writers", 20);
        var pause = Integer.getInteger("pause", 500);
        var seconds = Integer.getInteger("seconds", 30);
        var gossip = Duration.ofMillis(Integer.getInteger("gossip", 1000));

        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var registry = new SimpleMeterRegistry();
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        var metrics = new MicrometerChoamMetrics(origin, registry);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, n)
                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                               .toList();
        DynamicContext<Member> context = DynamicContext.newBuilder().setCardinality(n).build();
        members.forEach(context::activate);

        var params = Parameters.newBuilder().setGossipDuration(gossip).setFoundWithoutStore(true);
        params.setFounding(Founders.among(context, params.settings(_ -> List.of()), origin.prefix(entropy.nextLong())));
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var prefix = UUID.randomUUID().toString();
        var routers = new ArrayList<Router>();
        var choams = new ArrayList<CHOAM>();
        // for each transaction when it was executed on each member
        var executed = new ConcurrentHashMap<Digest, ConcurrentLinkedQueue<Long>>();
        var measuring = new AtomicBoolean();
        var lagging = new ConcurrentHashMap<Digest, ConcurrentLinkedQueue<Long>>();
        var first = new ConcurrentHashMap<Digest, Long>();
        for (var m : members) {
            var router = new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder().setTarget(2 * n), executor);
            routers.add(router);
            var processor = new TransactionExecutor() {
                @SuppressWarnings({ "unchecked", "rawtypes" })
                @Override
                public void execute(int index, Digest hash, Transaction t, CompletableFuture f) {
                    if (measuring.get()) {
                        var now = System.nanoTime();
                        var began = first.putIfAbsent(hash, now);
                        lagging.computeIfAbsent(m.getId(), _ -> new ConcurrentLinkedQueue<>()).add(began == null ? 0 : now - began);
                        executed.computeIfAbsent(hash, _ -> new ConcurrentLinkedQueue<>()).add(System.nanoTime());
                    }
                    if (f != null) {
                        f.completeAsync(Object::new, executor);
                    }
                }
            };
            params.getProducer().ethereal().setSigner(m);
            choams.add(new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                               .setMember(m)
                                                               .setMetrics(metrics)
                                                               .setCommunications(router)
                                                               .setProcessor(processor)
                                                               .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                               .setContext(context)
                                                               .build())));
        }
        var random = new byte[bytes];
        var latencies = new ConcurrentLinkedQueue<Long>();
        var failed = new AtomicLong();
        var running = new AtomicBoolean(true);
        try {
            routers.forEach(Router::start);
            choams.forEach(CHOAM::start);
            assertTrue(Utils.waitForCondition(120_000, 500, () -> choams.stream().allMatch(CHOAM::active)), "not active");
            for (int i = 0; i < writers; i++) {
                var session = choams.get(i % n).getSession();
                executor.execute(() -> {
                    while (running.get()) {
                        try {
                            var content = new byte[bytes];
                            ThreadLocalRandom.current().nextBytes(content);
                            var began = System.nanoTime();
                            session.submit(ByteMessage.newBuilder().setContents(ByteString.copyFrom(content)).build(),
                                           Duration.ofSeconds(20)).get();
                            if (measuring.get()) {
                                latencies.add(System.nanoTime() - began);
                            }
                            Thread.sleep(pause);
                        } catch (Exception e) {
                            failed.incrementAndGet();
                        }
                    }
                });
            }
            Thread.sleep(10_000);
            var before = sizes(registry);
            var cpu = ProcessHandle.current().info().totalCpuDuration().orElseThrow();
            var height = choams.getFirst().currentHeight();
            measuring.set(true);
            Thread.sleep(seconds * 1000L);
            measuring.set(false);
            var after = sizes(registry);
            var blocks = choams.getFirst().currentHeight().longValue() - height.longValue();
            cpu = ProcessHandle.current().info().totalCpuDuration().orElseThrow().minus(cpu);
            running.set(false);
            Thread.sleep(1000);

            var writes = latencies.size();
            var line = new StringBuilder("TRAFFIC n=%d rings=%d bytes=%d gossip=%d writes/s=%.0f blocks/s=%.1f failed=%d cpu=%.2f |".formatted(
            n, context.getRingCount(), bytes, gossip.toMillis(), (double) writes / seconds, (double) blocks / seconds,
            failed.get(), cpu.toMillis() / 1000d / seconds));
            var total = 0d;
            for (var name : before.keySet()) {
                var sent = (after.get(name) - before.get(name)) / seconds / n / 1000;
                if (!name.contains("count")) {
                    total += sent;
                }
                line.append(" %s=%.0f".formatted(name, name.contains("count") ? sent * 1000 : sent));
            }
            line.append(" total=%.0f kB/s | copies=%.1f".formatted(total, total * 1000 * seconds / ((double) writes * bytes)));
            line.append(" | write ms ").append(percentiles(new ArrayList<>(latencies)));
            var lags = executed.values().stream().filter(times -> times.size() == n)
                               .map(times -> Collections.max(times) - Collections.min(times)).collect(Collectors.toList());
            line.append(" | first to last ms ").append(percentiles(lags));
            System.out.println(line);
            for (var c : choams) {
                System.out.println("MEMBER %s lag ms %s %s".formatted(c.getId(), percentiles(new ArrayList<>(lagging.getOrDefault(c.getId(), new ConcurrentLinkedQueue<>()))), c.logState()));
            }
        } finally {
            running.set(false);
            choams.forEach(CHOAM::stop);
            routers.forEach(r -> r.close(Duration.ZERO));
            executor.shutdownNow();
        }
    }

    private static Map<String, Double> sizes(SimpleMeterRegistry registry) {
        var sizes = new LinkedHashMap<String, Double>();
        for (var name : List.of("beg.gossip.outbound.bytes", "beg.gossip.reply.outbound.bytes", "beg.update.outbound.bytes")) {
            var found = registry.find(name).summaries();
            sizes.put(name.replace("beg.", "").replace(".outbound.bytes", ""),
                      found.stream().mapToDouble(s -> s.totalAmount()).sum());
            sizes.put(name.replace("beg.", "").replace(".outbound.bytes", ".count"),
                      found.stream().mapToDouble(s -> s.count()).sum());
        }
        return sizes;
    }

    private static String percentiles(List<Long> nanos) {
        if (nanos.isEmpty()) {
            return "none";
        }
        Collections.sort(nanos);
        return IntStream.of(50, 95, 99)
                        .mapToObj(p -> "%.0f".formatted(nanos.get(Math.min(nanos.size() - 1, nanos.size() * p / 100)) / 1e6))
                        .collect(Collectors.joining("/"));
    }
}
