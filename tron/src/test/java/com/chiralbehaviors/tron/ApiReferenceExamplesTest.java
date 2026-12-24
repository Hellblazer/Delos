/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.chiralbehaviors.tron;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The state machine example of docs/API_REFERENCE.md. The text between "// example:x" and "// end:x" is the document's block "x";
 * ApiReferenceSyncTest in the model module fails when the two differ
 */
public class ApiReferenceExamplesTest {

    // example:fsm
    // What the transitions act on
    public interface Order {
        void notifyShipped();
    }

    // The events. A state overrides those it accepts; the rest are invalid
    public interface OrderFsm extends FsmExecutor<Order, OrderFsm> {
        default OrderFsm ship() {
            throw fsm().invalidTransitionOn();
        }

        default OrderFsm deliver() {
            throw fsm().invalidTransitionOn();
        }
    }

    public enum OrderState implements OrderFsm {
        PENDING {
            @Override
            public OrderFsm ship() {
                return SHIPPED;
            }
        },
        SHIPPED {
            @Entry
            public void notifyCustomer() {
                context().notifyShipped();
            }

            @Override
            public OrderFsm deliver() {
                return DELIVERED;
            }
        },
        DELIVERED
    }
    // end:fsm

    @Test
    public void fsm() {
        var shipped = new AtomicInteger();
        Order order = shipped::incrementAndGet;

        // example:fsm
        // Create the FSM and fire events
        var fsm = Fsm.construct(order, OrderFsm.class, OrderState.PENDING, true);
        fsm.getTransitions().ship();
        fsm.getTransitions().deliver();

        assert fsm.getCurrentState() == OrderState.DELIVERED;
        // end:fsm

        assertEquals(1, shipped.get());
        assertEquals(OrderState.DELIVERED, fsm.getCurrentState());
    }
}
