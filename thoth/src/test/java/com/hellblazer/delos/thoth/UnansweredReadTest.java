/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.Unanswered;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A read that the group did not answer is not the answer that there is nothing
 *
 * @author hal.hildebrand
 */
public class UnansweredReadTest extends AbstractDhtTest {
    private volatile CountDownLatch held; // the replicas do not answer before this

    @AfterEach
    public void answerAgain() {
        if (held != null) {
            held.countDown();
        }
    }

    @Test
    public void unknownIsAnAnswer() {
        start();
        assertNull(dhts.firstEntry().getValue().asKERL().getKeyEvent(someone().getEvent().getCoordinates()));
    }

    @Test
    public void aDhtThatIsNotStartedDoesNotKnow() {
        reads();
        start();
        dhts.firstEntry().getValue().stop();
        reads();
    }

    @Test
    public void anInterruptedReadDoesNotKnow() {
        start();
        held = new CountDownLatch(1); // a read that has its answer returns it, interrupted or not
        var log = dhts.firstEntry().getValue().asKERL();
        for (Executable read : new Executable[] { () -> log.getKeyState(someone().getIdentifier().getIdentifier()),
                                                  () -> log.getKeyEvent(someone().getEvent().getCoordinates()) }) {
            Thread.currentThread().interrupt();
            unanswered(read);
            assertTrue(Thread.interrupted());
        }
    }

    @Test
    public void aReadWithoutAMajorityDoesNotKnow() {
        var first = dhts.firstKey();
        routers.get(first).start();
        dhts.get(first).start(Duration.ofSeconds(60));
        reads();
    }

    private void reads() {
        var dht = dhts.firstEntry().getValue();
        var log = dht.asKERL();
        var identifier = someone().getIdentifier().getIdentifier();
        unanswered(() -> log.getKeyState(identifier));
        unanswered(() -> log.getKeyEvent(someone().getEvent().getCoordinates()));
        // and nothing is verified with it
        assertFalse(dht.getAni().eventValidation(Duration.ofSeconds(1)).validate(identifier));
    }

    private ControlledIdentifierMember someone() {
        return (ControlledIdentifierMember) dhts.lastKey();
    }

    private void start() {
        routers.values().forEach(r -> r.start());
        dhts.values().forEach(d -> d.start(Duration.ofSeconds(60)));
    }

    @Override
    protected BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap() {
        return (_, log) -> (KERL.AppendKERL) Proxy.newProxyInstance(getClass().getClassLoader(),
                                                                    new Class<?>[] { KERL.AppendKERL.class },
                                                                    (_, method, args) -> {
                                                                        if (held != null) {
                                                                            held.await();
                                                                        }
                                                                        try {
                                                                            return method.invoke(log, args);
                                                                        } catch (InvocationTargetException e) {
                                                                            throw e.getCause();
                                                                        }
                                                                    });
    }

    private void unanswered(Executable read) {
        assertInstanceOf(Unanswered.class, assertThrows(RuntimeException.class, read));
    }
}
