/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.chiralbehaviors.tron;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** An exit action cannot leave the state for another one than that of the transition it is part of */
public class ExitActionTransitionTest {

    @Test
    public void isRefused() {
        var events = new ArrayList<String>();
        var transitions = new AtomicReference<Event>();
        var refused = new AtomicReference<RuntimeException>();
        var fsm = Fsm.construct((Listener) event -> {
            events.add(event);
            if (event.equals("exit A") && refused.get() == null) {
                refused.set(assertThrows(IllegalStateException.class, () -> transitions.get().finish()));
            }
        }, Event.class, S.A, true);
        transitions.set(fsm.getTransitions());

        fsm.getTransitions().go();

        assertEquals(List.of("exit A", "enter B"), events);
        assertEquals(S.B, fsm.getCurrentState());

        fsm.getTransitions().finish(); // the exit action is over

        assertEquals(S.C, fsm.getCurrentState());
    }

    @Test
    public void staysInTheStateIfNotCaught() {
        var transitions = new AtomicReference<Event>();
        var fsm = Fsm.construct((Listener) event -> {
            var once = event.equals("exit A") ? transitions.getAndSet(null) : null;
            if (once != null) {
                once.finish();
            }
        }, Event.class, S.A, true);
        transitions.set(fsm.getTransitions());

        assertThrows(IllegalStateException.class, () -> fsm.getTransitions().go());
        assertEquals(S.A, fsm.getCurrentState());
    }

    /** The state it was to return to is still there to return to */
    @Test
    public void refusedPopCanBeRepeated() {
        var transitions = new AtomicReference<Event>();
        var refuse = new AtomicBoolean(true);
        var fsm = Fsm.construct((Listener) event -> {
            if (event.equals("exit D") && refuse.get()) {
                transitions.get().finish();
            }
        }, Event.class, S.C, true);
        transitions.set(fsm.getTransitions());
        fsm.getTransitions().push();
        assertEquals(S.D, fsm.getCurrentState());

        assertThrows(IllegalStateException.class, () -> fsm.getTransitions().pop());
        assertEquals(S.D, fsm.getCurrentState());
        refuse.set(false);
        fsm.getTransitions().pop();

        assertEquals(S.C, fsm.getCurrentState());
    }

    public enum S implements Event {
        A {
            @Override
            public Event finish() {
                return C;
            }

            @Override
            public Event go() {
                return B;
            }

            @Exit
            public void leave() {
                context().event("exit A");
            }
        }, B {
            @Entry
            public void enter() {
                context().event("enter B");
            }

            @Override
            public Event finish() {
                return C;
            }
        }, C {
            @Override
            public Event push() {
                fsm().push(D);
                return null;
            }
        }, D {
            @Exit
            public void leave() {
                context().event("exit D");
            }

            @Override
            public Event pop() {
                fsm().pop();
                return null;
            }
        }
    }

    public interface Event extends FsmExecutor<Listener, Event> {
        default Event finish() {
            throw fsm().invalidTransitionOn();
        }

        default Event go() {
            throw fsm().invalidTransitionOn();
        }

        default Event pop() {
            throw fsm().invalidTransitionOn();
        }

        default Event push() {
            throw fsm().invalidTransitionOn();
        }
    }

    public interface Listener {
        void event(String event);
    }
}
