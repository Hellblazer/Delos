/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A replica that takes a request and does not answer costs a read or a write neither its result nor its time
 *
 * @author hal.hildebrand
 */
public class SilentReplicaTest extends AbstractDhtTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(4);

    private final CountDownLatch over = new CountDownLatch(1);
    private final Map<KerlDHT, Digest> ids = new ConcurrentHashMap<>();
    private volatile Digest      silent;

    @AfterEach
    public void speakAgain() {
        over.countDown();
    }

    @Test
    public void readsAndWritesGoOn() throws Exception {
        for (var member : identities.keySet()) {
            // each has all others as replicas from the start
            dhts.put(member, dhtOf(member));
        }
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(d -> d.start(Duration.ofSeconds(600)));
        var asks = dhts.firstEntry();
        silent = dhts.lastKey().getId();

        for (var identifier : identities.values()) {
            var event = kerl.getKeyEvent(identifier.getCoordinates());
            var ident = identifier.getIdentifier().toIdent();

            inTime("write", () -> assertNotNull(asks.getValue().append(event.toKeyEvent_())));
            inTime("read of the key state", () -> assertEquals(event.getCoordinates().toEventCoords(), asks.getValue()
                                                                                                          .getKeyState(ident)
                                                                                                          .getCoordinates()));
            inTime("read of the event", () -> assertEquals(event.getCoordinates().toEventCoords(),
                                                           coordinatesOf(asks.getValue()
                                                                             .getKeyEvent(event.getCoordinates()
                                                                                               .toEventCoords()))));
            inTime("read of the log", () -> assertEquals(1, asks.getValue().getKERL(ident).getEventsCount()));
        }
    }

    private static EventCoords coordinatesOf(KeyEvent_ event) {
        return ProtobufEventFactory.from(event).getCoordinates().toEventCoords();
    }

    private void inTime(String what, Runnable operation) {
        var start = System.nanoTime();
        operation.run();
        var took = Duration.ofNanos(System.nanoTime() - start);
        assertTrue(took.compareTo(TIMEOUT.dividedBy(2)) < 0, "%s took: %s".formatted(what, took));
    }

    @Override
    protected void instantiate(SigningMember member, DynamicContext<Member> context,
                               ConcurrentSkipListMap<Digest, Member> serverMembers) {
        context.activate(member);
        routers.put(member, new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(2)));
    }

    private KerlDHT dhtOf(SigningMember member) {
        var pool = JdbcConnectionPool.create(
        String.format("jdbc:h2:mem:%s-%s;DB_CLOSE_ON_EXIT=FALSE", member.getId(), prefix), "", "");
        pool.setMaxConnections(10);
        var dht = new KerlDHT(Duration.ofMillis(5), context, member, wrap(), pool, DigestAlgorithm.DEFAULT,
                              routers.get(member), TIMEOUT, 0.0125, null);
        ids.put(dht, member.getId());
        return dht;
    }

    @Override
    protected BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap() {
        return (dht, log) -> (KERL.AppendKERL) Proxy.newProxyInstance(getClass().getClassLoader(),
                                                                      new Class<?>[] { KERL.AppendKERL.class },
                                                                      (_, method, args) -> {
                                                                          if (silent != null && silent.equals(ids.get(dht))) {
                                                                              over.await();
                                                                          }
                                                                          try {
                                                                              return method.invoke(log, args);
                                                                          } catch (InvocationTargetException e) {
                                                                              throw e.getCause();
                                                                          }
                                                                      });
    }
}
