# FSM Workflow Demo

An order that goes through its states, as a state machine made of a Java enum. It runs in memory: nothing in it goes
through consensus. The part on Delos below is a sketch of how one could connect them.

## Overview

- `OrderState` is an enum with a method for each event, which gives the next state
- `Order` holds the state and the times of its changes
- An event that a state does not have throws at run time

### Architecture

```
┌─────────────────────────────────────────────────────────┐
│           Order Processing FSM Workflow                 │
│         (Event-Driven State Machine)                    │
└─────────────────────────────────────────────────────────┘
         │
         ├─→ OrderState (FSM with 5 states)
         │   ├─ PENDING (initial)
         │   ├─ CONFIRMED
         │   ├─ SHIPPED
         │   ├─ DELIVERED (terminal)
         │   └─ CANCELLED (terminal)
         │
         ├─→ Order (State Container)
         │   ├─ orderId
         │   ├─ customerId
         │   ├─ amount
         │   ├─ state (OrderState)
         │   └─ timestamps
         │
         └─→ Transitions (Event Handlers)
             ├─ confirm() - PENDING → CONFIRMED
             ├─ ship() - CONFIRMED → SHIPPED
             ├─ deliver() - SHIPPED → DELIVERED
             └─ cancel() - Any non-terminal → CANCELLED

State Diagram:
                    ┌─────────────────────────────────┐
                    │                                 │
                    ↓                                 ↓
              ┌──────────┐     confirm()     ┌──────────────┐
              │ PENDING  ├──────────────────→│  CONFIRMED   │
              └──────────┘                    └──────────────┘
                    │                                │
                    │ cancel()                       │ ship()
                    │                                │
                    ↓                                ↓
              ┌──────────┐                    ┌──────────┐
              │CANCELLED │                    │ SHIPPED  │
              │(terminal)│                    └──────────┘
              └──────────┘                           │
                                                     │ deliver()
                                                     │
                                                     ↓
                                              ┌───────────────┐
                                              │  DELIVERED    │
                                              │  (terminal)   │
                                              └───────────────┘
```

## Key Concepts

### 1. State Machine Using Enums

OrderState is an enum implementing `Fsm<OrderState>`:

```java
public enum OrderState implements Fsm<OrderState> {
    PENDING {
        @Override
        public OrderState confirm() {
            return CONFIRMED;
        }
    },
    CONFIRMED {
        @Override
        public OrderState ship() {
            return SHIPPED;
        }
    },
    // ...
}
```

The compiler knows the events and the states. It does not know which event a state allows.

### 2. Transition Validation

Each method throws `UnsupportedOperationException` for invalid transitions:

```java
public OrderState ship() {
    throw new UnsupportedOperationException("Cannot ship from state: " + this);
}
```

The Order class catches these and converts to `OrderStateException`:

```java
public void ship() {
    try {
        state = state.ship();
        updatedAt = Instant.now();
    } catch (UnsupportedOperationException e) {
        throw new OrderStateException(...);
    }
}
```

### 3. Terminal States

Some states are terminal (no further transitions):

```java
public boolean isTerminal() {
    return this == DELIVERED || this == CANCELLED;
}
```

`Order` refuses to cancel one of them:

```java
if (state.isTerminal()) {
    throw new OrderStateException("Cannot cancel from terminal state: " + state);
}
```

### 4. Event Handling

Events trigger state transitions:

```
Event: confirm()  →  PENDING → CONFIRMED
Event: ship()     →  CONFIRMED → SHIPPED
Event: deliver()  →  SHIPPED → DELIVERED
Event: cancel()   →  X → CANCELLED (from any non-terminal)
```

## Usage Example

### Basic Order Workflow

```java
// 1. Create order (starts in PENDING state)
Order order = new Order("order-123", "customer-456", 99.99);
System.out.println(order.getState());  // PENDING

// 2. Confirm order
order.confirm();
System.out.println(order.getState());  // CONFIRMED

// 3. Ship order
order.ship();
System.out.println(order.getState());  // SHIPPED

// 4. Deliver order
order.deliver();
System.out.println(order.getState());  // DELIVERED
System.out.println(order.isTerminal()); // true
```

### Cancellation Workflow

```java
Order order = new Order("order-789", "customer-111", 49.99);

// Confirm order
order.confirm();

// Cancel before shipping (allowed - not terminal yet)
order.cancel();
System.out.println(order.getState());  // CANCELLED

// Cannot transition from terminal state
try {
    order.ship();  // Throws OrderStateException
} catch (Order.OrderStateException e) {
    System.out.println("Invalid transition: " + e.getMessage());
}
```

### Invalid Transitions

```java
Order order = new Order("order-456", "customer-789", 199.99);

// Cannot ship without confirming
try {
    order.ship();  // Throws OrderStateException
} catch (Order.OrderStateException e) {
    System.out.println("Invalid transition: " + e.getMessage());
}

// Correct path:
order.confirm();  // PENDING → CONFIRMED ✓
order.ship();     // CONFIRMED → SHIPPED ✓
```

## State Machine Patterns

### 1. Happy Path (Linear Workflow)

```
PENDING → CONFIRMED → SHIPPED → DELIVERED
```

### 2. Early Cancellation

```
PENDING → CANCELLED
PENDING → CONFIRMED → CANCELLED
PENDING → CONFIRMED → SHIPPED → CANCELLED
```

### 3. Allowed vs Rejected Transitions

| From State | To State | Allowed |
|-----------|----------|---------|
| PENDING | CONFIRMED | yes |
| PENDING | CANCELLED | yes |
| CONFIRMED | SHIPPED | yes |
| CONFIRMED | CANCELLED | yes |
| SHIPPED | DELIVERED | yes |
| SHIPPED | CANCELLED | yes |
| DELIVERED | * | no |
| CANCELLED | * | no |

## Integration with Delos

### State Persistence via CHOAM

`loadOrderFromDatabase` and `submitTransaction` are the application's:

```java
public class OrderProcessor {
    private final SqlStateMachine sqlStateMachine;

    public void processOrderEvent(String orderId, String event) {
        var order = loadOrderFromDatabase(orderId);

        // Apply event via FSM
        switch (event) {
            case "confirm" -> order.confirm();
            case "ship" -> order.ship();
            case "deliver" -> order.deliver();
            case "cancel" -> order.cancel();
        }

        // Persist state change via consensus
        var txn = Txn.newBuilder()
                    .setBatchUpdate(mutator.batchOf(
                        "UPDATE orders SET state = ? WHERE order_id = ?",
                        List.of(List.of(order.getState().name(), orderId))))
                    .build();

        submitTransaction(txn);
    }
}
```

This reads the state before the transaction and writes it after, so two members that handle events of the same order at once can
overwrite each other. An update that names the old state as well (`WHERE order_id = ? AND state = ?`) does not.

### Event Sourcing Pattern

Use FSM with event sourcing to rebuild state:

```java
public Order rebuildOrderFromEvents(String orderId, List<String> events) {
    Order order = new Order(orderId, "customer", 0);

    for (String event : events) {
        switch (event) {
            case "confirm" -> order.confirm();
            case "ship" -> order.ship();
            case "deliver" -> order.deliver();
            case "cancel" -> order.cancel();
        }
    }

    return order;
}
```

## Testing

Run the FSM test suite:

```bash
./mvnw test -pl examples/fsm-workflow
```

### Test Coverage

- **Happy path**: PENDING → CONFIRMED → SHIPPED → DELIVERED
- **Cancellation**: Valid cancellations from each state
- **Invalid transitions**: Proper exception throwing
- **Terminal states**: No transitions from terminal states
- **Timestamp tracking**: Creation and update times
- **State descriptions**: Human-readable state information

## Advanced Patterns

### 1. Conditional Transitions

```java
public OrderState confirmIfReady(boolean paymentConfirmed) {
    if (!paymentConfirmed) {
        throw new InvalidOrderStateException("Payment not confirmed");
    }
    return CONFIRMED;
}
```

### 2. State Timeout

```java
public boolean isExpired(Duration timeout) {
    return Duration.between(createdAt, Instant.now()).compareTo(timeout) > 0;
}

// Usage:
if (order.isExpired(Duration.ofDays(1))) {
    order.cancel();  // Auto-cancel expired orders
}
```

### 3. Workflow Auditing

```java
private List<OrderStateChange> stateHistory = new ArrayList<>();

public void recordStateChange(OrderState from, OrderState to) {
    stateHistory.add(new OrderStateChange(from, to, Instant.now()));
}

public List<OrderStateChange> getHistory() {
    return new ArrayList<>(stateHistory);
}
```

## Related Documentation

- [Tron](../../tron/README.md), the framework for state machines
- [API reference](../../docs/API_REFERENCE.md)
- [CHOAM](../../choam/README.md)
