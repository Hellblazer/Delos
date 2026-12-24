/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Groups in which some of the members run an earlier build, all in this process. Each group has to agree on the
 * transactions, and no block may go round more often than in a group of one build.
 * <p>
 * It needs a checkout of the earlier build, compiled, so it runs only when told where that is:
 * <pre>
 * git worktree add --detach /some/dir e8a4a11f
 * (cd /some/dir &amp;&amp; ./mvnw compile -pl memberships,choam -am)
 * ./mvnw test -pl choam -am -Dtest=MixedBuildsTest -Dsurefire.failIfNoSpecifiedTests=false -Ddelos.earlier.build=/some/dir
 * </pre>
 * The earlier build has to take the parameters that {@link MixedBuildsMember} sets.
 */
@Tag("performance")
@EnabledIfSystemProperty(named = "delos.earlier.build", matches = ".+")
public class MixedBuildsTest {
    private static final String CHOAM_PKG  = "com.hellblazer.delos.choam.";
    private static final String BEG_PKG    = "com.hellblazer.delos.membership.messaging.beg.";
    private static final int    N          = 5;
    private static final int    TXNS       = 40;
    /** Received by a member, of each block. Without the keys of the earlier build it is about 300. */
    private static final double MAX_COPIES = 25;
    private static final Logger log        = LoggerFactory.getLogger(MixedBuildsTest.class);

    /** Loads CHOAM, the gossip and the state machine library from the earlier build, and the rest from this one */
    private static class EarlierBuild extends URLClassLoader {
        private EarlierBuild(Path checkout) throws MalformedURLException {
            super(new URL[] { classes(checkout, "choam"), classes(checkout, "memberships"),
                              location(MixedBuildsMember.class), location(com.chiralbehaviors.tron.Fsm.class) },
                  MixedBuildsTest.class.getClassLoader());
        }

        private static URL classes(Path checkout, String module) throws MalformedURLException {
            var classes = checkout.resolve(module).resolve("target").resolve("classes");
            assertTrue(Files.isDirectory(classes), "not compiled: " + classes);
            return classes.toUri().toURL();
        }

        private static URL location(Class<?> of) {
            return of.getProtectionDomain().getCodeSource().getLocation();
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            var own = name.startsWith(CHOAM_PKG) || name.startsWith(BEG_PKG) || name.startsWith("com.chiralbehaviors.tron.");
            if (!own || name.startsWith(CHOAM_PKG + "proto.")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                var c = findLoadedClass(name);
                return c != null ? c : findClass(name);
            }
        }
    }

    private record Node(Object it) {
        @SuppressWarnings("unchecked")
        private <T> T call(String method, Object... args) {
            try {
                var types = Arrays.stream(args).map(Object::getClass).toArray(Class<?>[]::new);
                return (T) it.getClass().getMethod(method, types).invoke(it, args);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    public void allOfThisBuild() throws Exception {
        group(0);
    }

    @Test
    public void oneOfTheEarlierBuild() throws Exception {
        group(1);
    }

    @Test
    public void twoOfTheEarlierBuild() throws Exception {
        group(2);
    }

    @Test
    public void threeOfTheEarlierBuild() throws Exception {
        group(3);
    }

    @Test
    public void fourOfTheEarlierBuild() throws Exception {
        group(4);
    }

    @Test
    public void allOfTheEarlierBuild() throws Exception {
        group(N);
    }

    private void group(int earlier) throws Exception {
        var checkout = Path.of(System.getProperty("delos.earlier.build"));
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, N)
                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                               .toList();
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, new ArrayList<Member>(members),
                                                3);
        var prefix = UUID.randomUUID().toString();
        var counts = new ConcurrentHashMap<String, AtomicInteger>();
        var routers = new ArrayList<Router>();
        var nodes = new ArrayList<Node>();
        var ledgers = new ArrayList<List<String>>();
        for (int i = 0; i < N; i++) {
            var loader = i < earlier ? new EarlierBuild(checkout) : MixedBuildsTest.class.getClassLoader();
            var router = new LocalServer(prefix, members.get(i)).router(
            ServerConnectionCache.newBuilder().setTarget(30), executor);
            routers.add(router);
            var ledger = new CopyOnWriteArrayList<String>();
            ledgers.add(ledger);
            nodes.add(new Node(loader.loadClass(CHOAM_PKG + "MixedBuildsMember")
                                     .getConstructor(SigningMember.class, StaticContext.class, Router.class, Map.class,
                                                     List.class)
                                     .newInstance(members.get(i), context, router, counts, ledger)));
        }
        try {
            assertEquals(earlier, nodes.stream().filter(n -> n.it.getClass() != MixedBuildsMember.class).count());
            routers.forEach(Router::start);
            nodes.forEach(n -> n.call("start"));
            assertTrue(Utils.waitForCondition(120_000, 50, () -> nodes.stream().allMatch(n -> n.<Boolean>call("active"))),
                       () -> "not active " + nodes.stream().map(n -> n.<String>call("state")).toList());
            // Leave out the copies of the first blocks
            Thread.sleep(3_000);
            int before = received(counts);
            long from = nodes.getFirst().<Long>call("height");
            for (int t = 0; t < TXNS; t++) {
                submit(nodes.get(t % N), "txn-" + t);
            }
            assertTrue(Utils.waitForCondition(60_000, 50, () -> nodes.stream().map(n -> n.call("head")).distinct().count()
            == 1 && ledgers.stream().allMatch(l -> l.size() >= TXNS)), "heads differ");
            // The copies of the last blocks go on arriving until the blocks have aged
            Thread.sleep(12_000);
            long blocks = nodes.getFirst().<Long>call("height") - from;
            assertEquals(1, ledgers.stream().map(List::copyOf).distinct().count(), "ledgers differ");
            double copies = (received(counts) - before) / (double) (blocks * N);
            log.info("Members of the earlier build: {} of: {} blocks: {} copies of a block received by a member: {}",
                     earlier, N, blocks, Math.round(copies * 100) / 100.0);
            assertTrue(copies < MAX_COPIES, "copies of a block received by a member: " + copies);
        } finally {
            routers.forEach(r -> r.close(Duration.ofSeconds(0)));
            nodes.forEach(n -> n.call("stop"));
            executor.shutdownNow();
        }
    }

    private static void submit(Node node, String txn) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                node.<CompletableFuture<?>>call("submit", txn).get(60, TimeUnit.SECONDS);
                return;
            } catch (CancellationException | ExecutionException | TimeoutException e) {
                log.info("Submitting again: {} after: {}", txn, e.toString());
                if (attempt == 10) {
                    throw e;
                }
            }
        }
    }

    private static int received(Map<String, AtomicInteger> counts) {
        return counts.computeIfAbsent("recordMessageAge", _ -> new AtomicInteger()).get();
    }
}
