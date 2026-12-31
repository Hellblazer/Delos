# Thoth

Thoth stores the key event logs of [Stereotomy](../stereotomy/README.md) in a distributed hash table, and checks them.

## How it works

`KerlDHT` places each identifier on the rings of the membership context. The members that follow it there, one for each
ring, keep its log in an H2 database.

- **A write** goes to those members and counts once a majority has taken it.
- **A read** asks them, and takes the answer that a majority gives.
- **Reconciliation** runs at an interval: a member compares what it should hold with another and fetches what it lacks.
  This also moves the logs when the membership changes. When members have left, one that may hold more than before asks all
  others without waiting for the interval.
- **Lost logs**: if all members that hold a log leave before another one has fetched it, the group does not have it any
  more. That can happen only in a group with more members than hold each log. It is back when one of them comes back with
  its store, or when somebody writes it again. Nothing reports the loss.
- **Every member checks** an event before it stores it, by the rules in
  [ADR-0018](../docs/adr/0018-key-history-rules.md). An event of a delegated identifier counts only with the seal of its
  delegator.

The answers are signed. After a majority has agreed, `DhtValidationPipeline` checks the content once more. This check
advises only: a failure is logged and reported, and the answer is still used.

`ThothByzantineStateProvider` counts failed checks, failed signatures, missed quorums, timeouts and lost connections for
each member. With a `ByzantineIntelligenceCoordinator` these reach the other layers. See
[ADR-0013](../docs/adr/0013-thoth-byzantine-fault-tolerance.md).

## Classes

| Class | Use |
|-------|-----|
| `KerlDHT` | The DHT. `start(Duration)`, `stop()`, `nextView(ViewChange)`, `asKERL()`, and the calls of `ProtoKERLService` |
| `Ani` | Checks events against a KERL. Gives an `EventValidation`, a `CertificateValidator` and `Verifiers` |
| `Maat` | A KERL that takes an establishment event only with enough signatures of its validators |
| `KerlSpace` | The database side of reconciliation |
| `Thoth` | The control interface of a node with a delegated identifier |
| `Publisher`, `DirectPublisher` | Publish events and validations to a KERL |

A `KerlDHT` needs a context, a `SigningMember`, a connection pool, a `Router` and a timeout. `KerlDhtTest` shows a group of
them in one process, and `ProcessDomain` in `model` one in a node. Settings are constructor arguments: there is no
configuration file and no command line tool.

`isHealthy()` and `getHealthSnapshot()` say how the DHT is doing, by the metrics that it was given. The threads are
described in [THREAD_SAFETY.md](src/main/java/com/hellblazer/delos/thoth/THREAD_SAFETY.md).

## Limits

- A delegator that contradicts itself can leave members with different logs of its delegate. See
  [ADR-0018](../docs/adr/0018-key-history-rules.md).
- No size or speed limits have been worked out.

## Tests

```bash
./mvnw test -pl thoth
```
