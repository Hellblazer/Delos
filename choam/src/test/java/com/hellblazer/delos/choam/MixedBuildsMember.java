/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.Message;
import com.google.protobuf.StringValue;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.choam.proto.Genesis;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.ChoamMetrics;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.MicrometerChoamMetrics;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.messaging.beg.BegMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.joou.ULong;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/** One member of {@link MixedBuildsTest}, run with the CHOAM and gossip classes of whichever loader loaded this class */
public class MixedBuildsMember {
    private final CHOAM choam;

    public MixedBuildsMember(SigningMember m, StaticContext<Member> context, Router router, Map<String, AtomicInteger> counts,
                   List<String> ledger) {
        var real = new MicrometerChoamMetrics(context.getId(), new SimpleMeterRegistry());
        var beg = proxy(BegMetrics.class, real.getCombineMetrics(), null, counts);
        var metrics = proxy(ChoamMetrics.class, real, beg, counts);
        var params = Parameters.newBuilder()
                               .setGenerateGenesis(true)
                               .setGenesisViewId(context.getId())
                               .setGossipDuration(Duration.ofMillis(25))
                               .setProducer(Parameters.ProducerParameters.newBuilder()
                                                                         .setGossipDuration(Duration.ofMillis(25))
                                                                         .setBatchInterval(Duration.ofMillis(50))
                                                                         .build())
                               .setCheckpointBlockDelta(3);
        params.getProducer().ethereal().setSigner(m).setNumberOfEpochs(12).setEpochLength(33);
        choam = new CHOAM(params.build(Parameters.RuntimeParameters.newBuilder()
                                                                   .setMember(m)
                                                                   .setMetrics(metrics)
                                                                   .setCommunications(router)
                                                                   .setRestorer(
                                                                   Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                   .setProcessor((_, _, t, f) -> {
                                                                       ledger.add(text(t));
                                                                       if (f != null) {
                                                                           f.complete(null);
                                                                       }
                                                                   })
                                                                   .setContext(context)
                                                                   .build()));
    }

    /** The header that an earlier build makes for a genesis block. It names the hash of the initial view only */
    public static Header formerHeader(DigestAlgorithm algorithm, Message body, Digest previous, ULong height,
                                      ULong lastCheckpoint, Digest lastCheckpointHash, ULong lastReconfig,
                                      Digest lastReconfigHash) {
        return HashedBlock.buildHeader(algorithm, ((Genesis) body).getInitialView(), previous, height, lastCheckpoint,
                                       lastCheckpointHash, lastReconfig, lastReconfigHash);
    }

    private static String text(Transaction t) {
        try {
            return StringValue.parseFrom(t.getContent()).getValue();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T real, Object combine, Map<String, AtomicInteger> counts) {
        InvocationHandler h = (_, method, args) -> {
            if (combine != null && method.getName().equals("getCombineMetrics")) {
                return combine;
            }
            if (combine == null) {
                counts.computeIfAbsent(method.getName(), _ -> new AtomicInteger()).incrementAndGet();
            }
            try {
                return method.invoke(real, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
        return (T) Proxy.newProxyInstance(MixedBuildsMember.class.getClassLoader(), new Class<?>[] { type }, h);
    }

    public Boolean active() {
        return choam.active();
    }

    public Digest head() {
        return choam.blockChainState().getHead().hash;
    }

    public Long height() {
        var h = choam.blockChainState().getHead().height();
        return h == null ? -1L : h.longValue();
    }

    public String state() {
        return choam.logState();
    }

    public void start() {
        choam.start();
    }

    public void stop() {
        choam.stop();
    }

    public CompletableFuture<?> submit(String text) throws Exception {
        return choam.getSession().submit(StringValue.of(text), Duration.ofSeconds(30));
    }
}
