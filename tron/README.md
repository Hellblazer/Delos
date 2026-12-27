# Tron

A simple framework for creating Finite State Machines (FSMs) in Java using Enums, Annotations, and Reflection.
[CHOAM](../choam/README.md) is driven by it.

## How it works

- **States** are the constants of an enum.
- **Transitions** are the methods of an interface that the enum implements. A method returns the next state, or `null` to
  stay in the present one.
- **Context** is the application's own type. The states call it to get anything done.
- **Entry and exit actions** are methods of a state, annotated with `@Entry` and `@Exit`. They have no parameter, or the
  context. An exit action cannot fire a transition of its own state machine.
- **Push and pop** keep a stack of states: a transition can push another state, with a transition map of its own if
  wanted, and return to the first one later.

A transition that a state does not override throws `InvalidTransition`, if the interface says so as below, or whatever
the interface or a method marked `@Default` does.

## Example

```java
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

// true: more than one thread fires transitions
var fsm = Fsm.construct(order, OrderFsm.class, OrderState.PENDING, true);
fsm.getTransitions().ship();
fsm.getTransitions().deliver();
```

The [API reference](../docs/API_REFERENCE.md#tron-finite-state-machines) has the rest. Larger examples, a telephone, a
protocol and a task among them, are in `tron/src/test/java/com/chiralbehaviors/tron/examples`, and the real thing is in
`choam/src/main/java/com/hellblazer/delos/choam/fsm`.

`MicrometerFsmMetrics` counts transitions and times them (`fsm.transitions`, `fsm.transition.latency` and others), if it
is given to the `Fsm`.

## Tests

```bash
./mvnw test -pl tron
```
