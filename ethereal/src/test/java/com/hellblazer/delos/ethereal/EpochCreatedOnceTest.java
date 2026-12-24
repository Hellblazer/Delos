package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Have;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A new epoch is reached by two roads at once, the node's own unit and a peer's gossip. It is created once: a second
 * instance replaces the first, and a unit put into the first is never sent to anyone.
 */
public class EpochCreatedOnceTest {

    @Test
    @Timeout(60)
    public void oneEpochWhenTwoThreadsReachItTogether() throws Exception {
        var config = Config.newBuilder().setnProc((short) 4).setSigner(mock(Signer.class)).build();
        var creating = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var held = new AtomicBoolean();
        var opened = new CopyOnWriteArrayList<Integer>();
        var ethereal = new Ethereal(config, 1024 * 1024, mock(DataSource.class),
                                    (_, _) -> {
                                    }, opened::add, "epoch", new Verifier[4]);
        var gossip = Gossip.newBuilder().addHaves(Have.newBuilder().setEpoch(0)).build();
        holdTheFirstEpochRegistered(ethereal, held, creating, release);

        var first = Thread.ofPlatform().start(() -> ethereal.processor().gossip(gossip));
        assertTrue(creating.await(30, TimeUnit.SECONDS));
        var second = Thread.ofPlatform().start(() -> ethereal.processor().gossip(gossip));
        second.join(2_000); // the second either makes an epoch of its own here or waits for the first
        release.countDown();
        first.join(30_000);
        second.join(30_000);

        assertEquals(List.of(0), opened);
    }

    /** Holds the first thread to register an epoch, after it has made it and before anything else can see it */
    private void holdTheFirstEpochRegistered(Ethereal ethereal, AtomicBoolean held, CountDownLatch creating,
                                             CountDownLatch release) throws ReflectiveOperationException {
        var field = Ethereal.class.getDeclaredField("epochs");
        field.setAccessible(true);
        field.set(ethereal, new ConcurrentHashMap<Integer, Object>() {
            @Override
            public Object put(Integer key, Object value) {
                if (held.compareAndSet(false, true)) {
                    creating.countDown();
                    try {
                        assertTrue(release.await(30, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return super.put(key, value);
            }
        });
    }
}
