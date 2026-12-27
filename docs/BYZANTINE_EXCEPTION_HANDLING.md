# Exceptions and Faulty Members

How to treat a failure that another member can bring about. The code follows this in the places named here. It has not been
checked line by line.

## A message from another member: refuse it, and go on

Any member can send anything. If handling a message can end a loop, a timer or a stream of ours, then a faulty member can
stop a healthy one. So a message that is refused is logged and dropped, and what serves the other members goes on.

```java
try {
    process(message);
} catch (IllegalArgumentException e) {
    log.warn("Refused message from: {}: {} on: {}", from, e.getMessage(), member.getId());
}
```

`ChRbcGossip` in `ethereal` is an example. The same holds for a call to another member that fails: `StatusRuntimeException` says
nothing about us.

Answer a request that is refused with a gRPC status. Don't return something that looks like a result.

## The execution of a transaction: the same failure everywhere

All members execute a transaction, and it has to fail on all of them alike and leave the same state. `SqlStateMachine` rolls the
transaction back, and hands on the failure after `ExceptionNormalizer` has taken out of it what differs between members:

| What | Becomes |
|------|---------|
| `Thread-12` | `Thread-*` |
| `@3e25a5` | `@*` |
| Timestamps | `[timestamp]` |
| Absolute paths | `[path]` |

In code that a transaction runs, don't put such things into a message, and don't decide by them.

A failure of the member itself, such as running out of memory or losing the database, is not a failure of the transaction. That
member has to stop, rather than go on with another state than the others.

## Signatures and certificates: refuse, never fall back

What cannot be verified doesn't count. There is no other path that takes it all the same. Check before the first effect, so that there
is nothing to undo.

## A fault of ours: say so early

A wrong parameter or a broken invariant is an error in the configuration or the code. Throw where it is found, at the start
if possible.

## Telling the detection

`ByzantineIntelligenceCoordinator` collects what the layers report about members. A layer reports through its
`ByzantineStateProvider`, for example `ThothByzantineStateProvider.recordValidationFailure`. That is optional and changes nothing about
how the message is treated. See [Adding a layer](development/adding-byzantine-layers.md).

Be careful with what you hold against a member. A call that fails can be the network, and a message passed on by a member may have been
made by another.

## Tests

A test of code that takes messages should have a member that sends wrong ones, and show that the others go on. See
[Tests with faulty members](TESTING_GUIDE.md).
