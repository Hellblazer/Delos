/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;
import com.hellblazer.delos.ethereal.LevelValues;
import com.hellblazer.delos.ethereal.memberships.comm.GossiperService;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Have;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Members take up a view at different times, so one that is ahead can gossip with a producer as soon as that has opened
 * its communications, while it is still being made. The first epoch begins with that.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class ProducerEarlyGossipTest {

    @Test
    public void gossipWhileTheProducerIsMade() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, 4)
                               .mapToObj(i -> stereotomy.newIdentifier())
                               .map(ControlledIdentifierMember::new)
                               .map(Member.class::cast)
                               .toList();
        var self = (ControlledIdentifierMember) members.getFirst();
        var viewId = DigestAlgorithm.DEFAULT.getOrigin().prefix(2);
        Context<Member> context = new StaticContext<>(viewId, 0.2, members, 3);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        var scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
        var router = spy(new LocalServer(UUID.randomUUID().toString(), self).router(ServerConnectionCache.newBuilder(),
                                                                                    executor));

        var begun = new CountDownLatch(1);
        var errors = new CopyOnWriteArrayList<String>();
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getLevel() == Level.ERROR) {
                    var thrown = event.getThrowableProxy();
                    errors.add(event.getFormattedMessage() + (thrown == null ? "" : ": " + thrown.getMessage()));
                } else if (event.getMessage().startsWith("new epoch: ")) {
                    begun.countDown();
                }
            }
        };
        var logger = (Logger) LoggerFactory.getLogger(Producer.class);
        var level = logger.getLevel();
        appender.start();
        logger.setLevel(Level.TRACE);
        logger.addAppender(appender);

        var nothing = new DigestBloomFilter(666, 1, 0.01).toBff();
        // Another member's gossip comes when the communications are open, and the rest of the constructor only after that
        doAnswer(call -> {
            var communications = call.callRealMethod();
            ((GossiperService) call.getArgument(2)).gossip(
            Gossip.newBuilder()
                  .addHaves(Have.newBuilder()
                                .setEpoch(0)
                                .setHaveUnits(nothing)
                                .setHavePreVotes(nothing)
                                .setHaveCommits(nothing))
                  .build(), members.get(1).getId());
            assertTrue(begun.await(10, TimeUnit.SECONDS), "the first epoch did not begin with the gossip");
            return communications;
        }).when(router).create(any(), any(), any(GossiperService.class), any(String.class), any(), any(), any());

        var params = Parameters.newBuilder()
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(self)
                                                       .setCommunications(router)
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        var pendingViews = new PendingViews(ImmutablePendingViews.EMPTY.add(viewId, context));
        var validators = members.stream().collect(Collectors.toMap(m -> m, m -> (Verifier) m));
        var view = new ViewContext(context, params, () -> pendingViews, self, validators, mock(BlockProducer.class));
        var last = new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                                   .setBlock(Block.newBuilder()
                                                                                                  .setReconfigure(
                                                                                                  Reconfigure.newBuilder()
                                                                                                             .setCheckpointTarget(
                                                                                                             1)))
                                                                                   .build());
        Producer producer = null;
        try {
            producer = new Producer(viewId.prefix(3), view, last, last, "early gossip", scheduler, _ -> true,
                                    LevelValues.unproven(DigestAlgorithm.DEFAULT));
            assertEquals(0, begun.getCount(), "no gossip came while the producer was made");

            // what the beginning of the epoch had to do is done after this
            var field = Producer.class.getDeclaredField("serialize");
            field.setAccessible(true);
            ((ExecutorService) field.get(producer)).submit(() -> {
            }).get(10, TimeUnit.SECONDS);
            assertEquals(List.of(), errors);
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(level);
            if (producer != null) {
                producer.stop();
            }
            router.close(Duration.ofSeconds(0));
            scheduler.shutdownNow();
            executor.shutdownNow();
        }
    }
}
