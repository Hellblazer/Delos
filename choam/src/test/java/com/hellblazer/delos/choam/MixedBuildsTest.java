/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.support.BlockBuilders;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.instruction.InvokeInstruction;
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
 * Groups in which some of the members run an earlier build, all in this process. The two builds make different genesis
 * blocks, so they cannot form a chain together. They can go on with one that has the genesis block of an earlier build,
 * which is how a group is upgraded: here the members of this build are made to form such a block. Each group has to
 * agree on the transactions, and no block may go round more often than in a group of one build.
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
    /** Of the members, those that form the genesis block */
    private static final int    FOUNDERS   = 4;
    private static final int    TXNS       = 40;
    /** Received by a member, of each block. Without the keys of the earlier build it is about 300. */
    private static final double MAX_COPIES = 25;
    private static final Logger log        = (Logger) LoggerFactory.getLogger(MixedBuildsTest.class);

    /** Loads CHOAM, the gossip and the state machine library of a build, and shares the rest with this test */
    private static class Build extends URLClassLoader {
        private final boolean formerGenesis;

        private Build(boolean formerGenesis, URL choam, URL memberships) {
            super(new URL[] { choam, memberships, location(MixedBuildsMember.class),
                              location(com.chiralbehaviors.tron.Fsm.class) }, MixedBuildsTest.class.getClassLoader());
            this.formerGenesis = formerGenesis;
        }

        private static Build earlier(Path checkout) throws MalformedURLException {
            return new Build(false, classes(checkout, "choam"), classes(checkout, "memberships"));
        }

        /** This build, except that it makes the header of a genesis block as an earlier build does */
        private static Build withFormerGenesis() {
            return new Build(true, location(CHOAM.class), location(BoundedEpidemicGossip.class));
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (!formerGenesis || !name.equals(BlockBuilders.class.getName())) {
                return super.findClass(name);
            }
            byte[] original;
            try (var is = getResourceAsStream(name.replace('.', '/') + ".class")) {
                original = is.readAllBytes();
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
            var replaced = new AtomicInteger();
            var member = MixedBuildsMember.class.describeConstable().orElseThrow();
            var changed = ClassFile.of()
                                   .transformClass(ClassFile.of().parse(original), ClassTransform.transformingMethodBodies(
                                   m -> m.methodName().equalsString("genesis"), (code, element) -> {
                                       if (element instanceof InvokeInstruction call && call.name()
                                                                                            .equalsString(
                                                                                            "buildHeader")) {
                                           replaced.incrementAndGet();
                                           code.invokestatic(member, "formerHeader", call.typeSymbol());
                                       } else {
                                           code.with(element);
                                       }
                                   }));
            assertEquals(1, replaced.get());
            return defineClass(name, changed, 0, changed.length);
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

    /** The members of the earlier build are the first, and some of either build are among those that form a genesis */
    @Test
    public void bothBuildsFormNoChain() throws Exception {
        for (int earlier = 1; earlier < N; earlier++) {
            formNoChain(earlier);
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

    private void formNoChain(int earlier) throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(GenesisAssembly.class);
        var told = ConcurrentHashMap.<String>newKeySet();
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                // the first is what this build says, and the second the earlier one
                if (event.getMessage().contains("certifies another genesis than") || event.getMessage()
                                                                                          .startsWith(
                                                                                          "Cannot validate reconfiguration")) {
                    told.add(event.getArgumentArray()[event.getArgumentArray().length - 1].toString());
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            group(earlier, false, (nodes, _, _) -> {
                assertTrue(Utils.waitForCondition(120_000, 50, () -> told.size() == FOUNDERS
                || nodes.stream().anyMatch(n -> n.<Long>call("height") >= 0)), told.toString());
                assertEquals(List.of(), nodes.stream().filter(n -> n.<Long>call("height") >= 0).toList());
            });
        } finally {
            logger.detachAppender(appender);
        }
    }

    private void group(int earlier) throws Exception {
        group(earlier, earlier > 0 && earlier < N, (nodes, ledgers, counts) -> agree(earlier, nodes, ledgers, counts));
    }

    private interface Check {
        void of(List<Node> nodes, List<List<String>> ledgers, Map<String, AtomicInteger> counts) throws Exception;
    }

    private void group(int earlier, boolean formerGenesis, Check check) throws Exception {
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
            var loader = i < earlier ? Build.earlier(checkout)
                                     : formerGenesis ? Build.withFormerGenesis() : MixedBuildsTest.class.getClassLoader();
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
            assertEquals(formerGenesis ? N : earlier,
                         nodes.stream().filter(n -> n.it.getClass() != MixedBuildsMember.class).count());
            routers.forEach(Router::start);
            nodes.forEach(n -> n.call("start"));
            check.of(nodes, ledgers, counts);
        } finally {
            routers.forEach(r -> r.close(Duration.ofSeconds(0)));
            nodes.forEach(n -> n.call("stop"));
            executor.shutdownNow();
        }
    }

    private static void agree(int earlier, List<Node> nodes, List<List<String>> ledgers,
                              Map<String, AtomicInteger> counts) throws Exception {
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
