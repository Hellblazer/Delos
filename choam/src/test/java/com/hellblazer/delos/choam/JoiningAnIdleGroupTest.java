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
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A member that gets the state of a group in the middle of a view is active from the next one on, whether it has a seat in
 * the committee or not. Where nothing is written a view ends once its epochs have passed at the slowest pace, so that says
 * how long a new member waits.
 *
 * @author hal.hildebrand
 */
@Timeout(300)
public class JoiningAnIdleGroupTest {
    private static final int      CHECKPOINT = 1; // blocks
    private static final int      EPOCHS     = 3;
    private static final int      FOUNDERS   = 4;
    private static final int      LEVELS     = 11;
    /** With the default, a second, this passes as well, and takes five times as long */
    private static final Duration PACE       = Duration.ofMillis(200);

    private final Map<Member, CHOAM>                  choams   = new HashMap<>();
    private final Map<Member, DynamicContext<Member>> contexts = new HashMap<>();
    private final ExecutorService                     executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<Member, Router>                 routers  = new HashMap<>();

    @AfterEach
    public void after() {
        choams.values().forEach(CHOAM::stop);
        routers.values().forEach(e -> e.close(Duration.ofSeconds(0)));
        executor.shutdown();
        FeatureFlagManager.getInstance().resetAll();
    }

    @Test
    public void isActiveWithinTwoViews() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<Member> members = IntStream.range(0, FOUNDERS + 1)
                                        .mapToObj(_ -> stereotomy.newIdentifier())
                                        .map(ControlledIdentifierMember::new)
                                        .map(m -> (Member) m)
                                        .toList();
        var founders = members.subList(0, FOUNDERS);
        var joiner = members.getLast();
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(20))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(20))
                                                              .setBatchInterval(Duration.ofMillis(50))
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setNumberOfEpochs(EPOCHS)
                                                                                 .setEpochLength(LEVELS)
                                                                                 .setSlowestPace(PACE))
                                                              .build())
                               .setCheckpointBlockDelta(CHECKPOINT);
        params.setFoundWithoutStore(true)
              .setFounding(Founding.of(founders, params.settings(_ -> List.of()), DigestAlgorithm.DEFAULT.getOrigin()));
        var prefix = UUID.randomUUID().toString();
        members.forEach(m -> {
            contexts.put(m, (DynamicContext<Member>) DynamicContext.newBuilder().setBias(3).build());
            routers.put(m, new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder().setTarget(10), executor));
            choams.put(m, choam((SigningMember) m, params.clone()));
        });
        founders.forEach(m -> founders.forEach(contexts.get(m)::activate));
        founders.forEach(this::start);
        assertTrue(Utils.waitForCondition(30_000, 20, () -> founders.stream().map(choams::get).allMatch(CHOAM::active)),
                   "the founders are not active");

        // Into the middle of a view that has a checkpoint: from an earlier one it would replay the change to this view, and
        // take part at once. Such a view has two blocks after the one that began it, the others one.
        var first = choams.get(founders.getFirst());
        var began = heightOfNextView(first);
        Thread.sleep(PACE.multipliedBy(LEVELS));
        for (var i = 0; i < 5 && first.currentHeight().longValue() != began + 2; i++) {
            began = heightOfNextView(first);
            Thread.sleep(PACE.multipliedBy(LEVELS));
        }
        assertEquals(began + 2, first.currentHeight().longValue(), "setup: no view with a checkpoint");
        members.forEach(m -> members.forEach(contexts.get(m)::activate));
        var seen = new HashSet<Digest>();
        var joinedIn = first.getViewId();
        start(joiner);
        var limit = PACE.multipliedBy(2L * EPOCHS * LEVELS).plusSeconds(20);
        var active = Utils.waitForCondition((int) limit.toMillis(), 20, () -> {
            seen.add(first.getViewId());
            return choams.get(joiner).active();
        });
        assertTrue(active, "not active after: " + limit + ", state: " + choams.get(joiner).logState());
        assertNotEquals(joinedIn, choams.get(joiner).getViewId(), "setup: it did not have to wait for the next view");
        assertTrue(seen.size() <= 3, "it took more than two views: " + seen.size());

        // what it submits is executed, by itself too
        choams.get(joiner)
              .getSession()
              .submit(ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("Hello")).build(),
                      Duration.ofSeconds(20))
              .get(30, TimeUnit.SECONDS);
    }

    private long heightOfNextView(CHOAM choam) throws Exception {
        var view = choam.getViewId();
        assertTrue(Utils.waitForCondition(120_000, 5, () -> !view.equals(choam.getViewId())), "the view stays");
        return choam.currentHeight().longValue();
    }

    private CHOAM choam(SigningMember m, Parameters.Builder params) {
        params.getProducer().ethereal().setSigner(m);
        return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                       .setMember(m)
                                                       .setCommunications(routers.get(m))
                                                       .setProcessor(new TransactionExecutor() {
                                                           @SuppressWarnings({ "rawtypes", "unchecked" })
                                                           @Override
                                                           public void execute(int index, Digest hash, Transaction tx,
                                                                               CompletableFuture onComplete) {
                                                               if (onComplete != null) {
                                                                   onComplete.completeAsync(Object::new, executor);
                                                               }
                                                           }
                                                       })
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .setContext(contexts.get(m))
                                                       .build()));
    }

    private void start(Member m) {
        routers.get(m).start();
        choams.get(m).start();
    }
}
