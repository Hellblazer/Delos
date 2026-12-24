package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.EpochProof;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Have;
import com.hellblazer.delos.ethereal.proto.Proof;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    /** Gossip creates epoch 1 while this node's first unit of it is looking the epoch up */
    @Test
    @Timeout(60)
    public void ownUnitIsKeptWhenItsEpochIsCreatedDuringTheLookup() throws Exception {
        var members = members();
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(members.get(0)).build();
        var ethereal = new Ethereal(config, 1024 * 1024, mock(DataSource.class), (_, _) -> {
        }, _ -> {
        }, "race", new Verifier[4]);
        var armed = new AtomicBoolean();
        var victim = Thread.currentThread();
        var epochs = new ConcurrentHashMap<Integer, Object>() {
            @Override
            public Object get(Object key) {
                var found = super.get(key);
                if (Thread.currentThread() == victim && found == null && Integer.valueOf(1).equals(key)
                && armed.compareAndSet(true, false)) {
                    gossipAndWait(ethereal, 1);
                }
                return found;
            }
        };
        replaceEpochs(ethereal, epochs);
        gossipAndWait(ethereal, 0);
        armed.set(true);

        var proof = EpochProof.newBuilder()
                              .setMsg(Proof.newBuilder().setEncodedId(PreUnit.id(10, (short) 0, 0)))
                              .build();
        var own = PreUnit.newFreeUnit((short) 0, 1, new Unit[4], 0, proof.toByteString(), config.digestAlgorithm(),
                                      members.get(0));
        var insert = Ethereal.class.getDeclaredMethod("insert", Unit.class);
        insert.setAccessible(true);
        insert.invoke(ethereal, own);

        assertFalse(armed.get(), "setup: the epoch was not created during the lookup");
        assertTrue(((Ethereal.epoch) epochs.get((Object) 1)).dag().contains(own.hash()),
                   "the node's own first unit of epoch 1 is dropped");
    }

    @Test
    @Timeout(60)
    public void noEpochIsCreatedAfterStop() throws Exception {
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(members().get(0)).build();
        var opened = new CopyOnWriteArrayList<Integer>();
        var ethereal = new Ethereal(config, 1024 * 1024, mock(DataSource.class), (_, _) -> {
        }, opened::add, "stopped", new Verifier[4]);
        ethereal.start();
        ethereal.stop();

        gossipAndWait(ethereal, 1); // a peer's message which was on its way

        assertEquals(List.of(0), opened);
    }

    private static void gossipAndWait(Ethereal ethereal, int epoch) {
        var gossip = Gossip.newBuilder().addHaves(Have.newBuilder().setEpoch(epoch)).build();
        var thread = Thread.ofPlatform().start(() -> ethereal.processor().gossip(gossip));
        try {
            thread.join(30_000);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<SigningMember> members() throws NoSuchAlgorithmException {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 8, 9 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        return IntStream.range(0, 4)
                        .mapToObj(_ -> stereotomy.newIdentifier())
                        .map(ControlledIdentifierMember::new)
                        .map(e -> (SigningMember) e)
                        .toList();
    }

    private static void replaceEpochs(Ethereal ethereal, Map<?, ?> epochs) throws ReflectiveOperationException {
        var field = Ethereal.class.getDeclaredField("epochs");
        field.setAccessible(true);
        field.set(ethereal, epochs);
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
