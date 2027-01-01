/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.fsm;

import com.chiralbehaviors.tron.Fsm;
import com.chiralbehaviors.tron.InvalidTransition;
import com.hellblazer.delos.choam.fsm.Combine.Mercantile;
import com.hellblazer.delos.choam.fsm.Driven.Earner;
import com.hellblazer.delos.choam.fsm.Reconfiguration.Reconfigure;
import com.hellblazer.delos.choam.support.StateTransitionMatrix;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;

/**
 * Every event in every state of the three machines. The tables have the events that a state takes: the state, the event, the
 * state after it, and what the machine has its context do, in that order. Any other event is invalid there. A machine
 * changes nothing on an invalid event, and the one that fired it gets an exception.
 *
 * @author hal.hildebrand
 */
public class StateMachineTest {

    @Test
    public void combine() {
        assertTable("""
                    INITIAL start RECOVERING awaitSynchronization
                    INITIAL rotateViewKeys INITIAL
                    INITIAL fail PROTOCOL_FAILURE fail
                    RECOVERING combine RECOVERING anchor
                    RECOVERING bootstrap BOOTSTRAPPING recover cancelTimer
                    RECOVERING regenerate REGENERATING cancelTimer regenerate
                    RECOVERING resume OPERATIONAL resume cancelTimer
                    RECOVERING rotateViewKeys RECOVERING
                    RECOVERING fail PROTOCOL_FAILURE cancelTimer fail
                    BOOTSTRAPPING combine BOOTSTRAPPING
                    BOOTSTRAPPING bootstrap BOOTSTRAPPING
                    BOOTSTRAPPING synchronizing SYNCHRONIZING
                    BOOTSTRAPPING synchronizationFailed RECOVERING awaitSynchronization
                    BOOTSTRAPPING rotateViewKeys BOOTSTRAPPING
                    BOOTSTRAPPING fail PROTOCOL_FAILURE fail
                    SYNCHRONIZING combine SYNCHRONIZING
                    SYNCHRONIZING rotateViewKeys SYNCHRONIZING rotateViewKeys
                    SYNCHRONIZING synchd OPERATIONAL
                    SYNCHRONIZING fail PROTOCOL_FAILURE fail
                    REGENERATING combine REGENERATING combine
                    REGENERATING rotateViewKeys OPERATIONAL rotateViewKeys
                    REGENERATING fail PROTOCOL_FAILURE fail
                    OPERATIONAL combine OPERATIONAL combine
                    OPERATIONAL beginCheckpoint CHECKPOINTING
                    OPERATIONAL rotateViewKeys OPERATIONAL rotateViewKeys
                    OPERATIONAL fail PROTOCOL_FAILURE fail
                    CHECKPOINTING combine CHECKPOINTING
                    CHECKPOINTING finishCheckpoint OPERATIONAL combine
                    CHECKPOINTING rotateViewKeys CHECKPOINTING rotateViewKeys
                    CHECKPOINTING fail PROTOCOL_FAILURE fail
                    """ + ignored(Mercantile.PROTOCOL_FAILURE, Combine.Transitions.class),
                    fired(Combine.class, Combine.Transitions.class, Mercantile.values()));
    }

    /** What is checked on a transition is written down in the matrix, apart from the machine */
    @Test
    public void theMatrixIsThatOfTheMachine() {
        var matrix = StateTransitionMatrix.getInstance();
        var size = 0;
        for (var line : fired(Combine.class, Combine.Transitions.class, Mercantile.values())) {
            var words = line.split(" ");
            var from = Mercantile.valueOf(words[0]);
            var spec = matrix.getTransition(from, words[1]).orElseThrow(() -> new AssertionError("Not there: " + line));
            // the machine returns no state where it pushes or pops one
            var isStacked = words[1].endsWith("Checkpoint");
            var to = words[0].equals(words[2]) || isStacked ? null : Mercantile.valueOf(words[2]);
            assertEquals(to, spec.target(), line);
            size++;
        }
        assertEquals(size, matrix.size());
    }

    @Test
    public void produce() {
        assertTable("""
                    INITIAL start ASSEMBLE assemble
                    INITIAL checkpoint CHECKPOINTING checkpoint
                    INITIAL newEpoch INITIAL
                    INITIAL newEpoch(last) INITIAL
                    INITIAL failed PROTOCOL_FAILURE fail
                    CHECKPOINTING checkpointed ASSEMBLE assemble
                    CHECKPOINTING newEpoch CHECKPOINTING
                    CHECKPOINTING newEpoch(last) CHECKPOINTING
                    CHECKPOINTING failed PROTOCOL_FAILURE fail
                    ASSEMBLE assembled SPICE
                    ASSEMBLE newEpoch ASSEMBLE
                    ASSEMBLE newEpoch(last) ASSEMBLE
                    ASSEMBLE failed PROTOCOL_FAILURE fail
                    SPICE assembled SPICE
                    SPICE viewComplete END_EPOCHS
                    SPICE newEpoch SPICE
                    SPICE newEpoch(last) SPICE
                    SPICE failed PROTOCOL_FAILURE fail
                    END_EPOCHS newEpoch END_EPOCHS
                    END_EPOCHS newEpoch(last) END_EPOCHS reconfigure
                    END_EPOCHS lastBlock COMPLETE complete
                    END_EPOCHS failed PROTOCOL_FAILURE fail
                    COMPLETE newEpoch COMPLETE
                    COMPLETE newEpoch(last) COMPLETE
                    COMPLETE failed PROTOCOL_FAILURE fail
                    """ + ignored(Earner.PROTOCOL_FAILURE, Driven.Transitions.class),
                    fired(Driven.class, Driven.Transitions.class, Earner.values()));
    }

    @Test
    public void reconfigure() {
        assertTable("""
                    AWAIT_ASSEMBLY proposed CONVIENE convened
                    AWAIT_ASSEMBLY failed PROTOCOL_FAILURE failed
                    CONVIENE proposed VIEW_AGREEMENT checkViews
                    CONVIENE countdownCompleted VIEW_AGREEMENT checkViews
                    CONVIENE failed PROTOCOL_FAILURE failed
                    VIEW_AGREEMENT proposed VIEW_AGREEMENT
                    VIEW_AGREEMENT viewAcquired GATHER checkAssembly
                    VIEW_AGREEMENT failed PROTOCOL_FAILURE failed
                    GATHER checkAssembly GATHER checkAssembly
                    GATHER chill CHILLIN chill
                    GATHER certified CERTIFICATION certify
                    GATHER givenUp GATHER
                    GATHER failed PROTOCOL_FAILURE failed
                    CHILLIN checkAssembly CHILLIN checkAssembly
                    CHILLIN chill CHILLIN
                    CHILLIN certified CERTIFICATION certify
                    CHILLIN countdownCompleted CERTIFICATION certify
                    CHILLIN givenUp GATHER checkAssembly
                    CHILLIN failed PROTOCOL_FAILURE failed
                    CERTIFICATION checkAssembly CERTIFICATION
                    CERTIFICATION certified RECONFIGURED complete
                    CERTIFICATION countdownCompleted RECONFIGURED complete
                    CERTIFICATION givenUp GATHER checkAssembly
                    CERTIFICATION failed PROTOCOL_FAILURE failed
                    RECONFIGURED checkAssembly RECONFIGURED
                    RECONFIGURED countdownCompleted RECONFIGURED
                    RECONFIGURED complete RECONFIGURED finish
                    RECONFIGURED givenUp GATHER checkAssembly
                    RECONFIGURED failed PROTOCOL_FAILURE failed
                    """ + ignored(Reconfigure.PROTOCOL_FAILURE, Reconfiguration.Transitions.class),
                    fired(Reconfiguration.class, Reconfiguration.Transitions.class, Reconfigure.values()));
    }

    private static void assertTable(String expected, List<String> actual) {
        assertEquals(expected.lines().sorted().collect(Collectors.joining("\n")),
                     actual.stream().sorted().collect(Collectors.joining("\n")));
    }

    /** All that a machine can be told, so that an event added to it has to be added to its table */
    private static List<Event> eventsOf(Class<?> transitions) {
        var events = new ArrayList<Event>();
        for (var method : transitions.getDeclaredMethods()) {
            if (method.isSynthetic() || !method.getReturnType().equals(transitions)) {
                continue;
            }
            if (method.getName().equals("newEpoch")) {
                events.add(new Event("newEpoch", method, new Object[] { 1, false }));
                events.add(new Event("newEpoch(last)", method, new Object[] { 1, true }));
            } else {
                events.add(new Event(method.getName(), method, new Object[method.getParameterCount()]));
            }
        }
        return events;
    }

    private static String ignored(Enum<?> state, Class<?> transitions) {
        return eventsOf(transitions).stream()
                                    .map(event -> "%s %s %s\n".formatted(state, event.name, state))
                                    .collect(Collectors.joining());
    }

    /** What comes of each event in each state, without those that are invalid */
    private static <C, T> List<String> fired(Class<C> contextType, Class<T> transitions, Enum<?>... states) {
        var lines = new ArrayList<String>();
        for (var state : states) {
            for (var event : eventsOf(transitions)) {
                var context = mock(contextType);
                var fsm = in(state, context, transitions);
                clearInvocations(context);
                var isValid = fire(event, fsm.getTransitions());
                var after = fsm.getCurrentState();
                var done = mockingDetails(context).getInvocations().stream().map(i -> i.getMethod().getName()).toList();
                if (isValid) {
                    lines.add(("%s %s %s %s".formatted(state, event.name, after, String.join(" ", done))).trim());
                } else {
                    assertEquals(state, after, event.name);
                    assertEquals(List.of(), done, state + " " + event.name);
                }
            }
        }
        return lines;
    }

    private static boolean fire(Event event, Object machine) {
        try {
            event.method.invoke(machine, event.arguments);
            return true;
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof InvalidTransition) {
                return false;
            }
            throw new AssertionError(event.name, e.getCause());
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    /** A machine in that state. This one is on top of the one it returns to, if it is of a checkpoint of the member */
    private static <C, T> Fsm<C, T> in(Enum<?> state, C context, Class<T> transitions) {
        var isStacked = state == Mercantile.CHECKPOINTING;
        var fsm = Fsm.construct(context, transitions, isStacked ? Mercantile.OPERATIONAL : state, true);
        if (isStacked) {
            ((Combine.Transitions) fsm.getTransitions()).beginCheckpoint();
        }
        return fsm;
    }

    private record Event(String name, Method method, Object[] arguments) {
    }
}
