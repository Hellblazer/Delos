# Architecture

How the modules of Delos fit together. Each has a README with the details, and the reasons for the larger choices are in
the [decision records](adr/).

## Layers

```mermaid
graph TD
    subgraph APP["Application"]
        model["model<br/>(domains)"]
        delphinius["delphinius<br/>(access control)"]
    end
    subgraph STATE["Consensus and state"]
        sqlstate["sql-state<br/>(SQL)"]
        choam["choam<br/>(replicated log)"]
        ethereal["ethereal<br/>(ordering)"]
    end
    subgraph ID["Membership and identity"]
        fireflies["fireflies<br/>(membership)"]
        gorgoneion["gorgoneion<br/>(admission)"]
        thoth["thoth<br/>(key logs)"]
        stereotomy["stereotomy<br/>(KERI)"]
    end
    subgraph INFRA["Infrastructure"]
        memberships["memberships<br/>(contexts, gossip, routers)"]
        protocols["protocols<br/>(gRPC, MTLS)"]
        cryptography["cryptography"]
    end
    tron["tron<br/>(state machines)"]

    model --> sqlstate
    model --> delphinius
    model --> thoth
    model --> fireflies
    sqlstate --> choam
    choam --> ethereal
    choam --> tron
    thoth --> stereotomy
    gorgoneion --> stereotomy
    fireflies --> memberships
    ethereal --> memberships
    stereotomy --> cryptography
    memberships --> protocols
    protocols --> cryptography
```

The arrows are the main ones, not all of them.

| Module | What it does | Begin with |
|--------|--------------|------------|
| cryptography | Digests, signatures, Bloom filters | `Digest`, `JohnHancock` |
| memberships | The members on their rings, gossip, routing of calls | `Context`, `Router` |
| stereotomy | Identifiers and key event logs | `Stereotomy` |
| thoth | Keeps the key event logs in a DHT | `KerlDHT` |
| gorgoneion | Admits new members | `Gorgoneion` |
| fireflies | Agrees on who is a member | `View` |
| ethereal | Puts data in one order, for a fixed set of members | `Ethereal` |
| choam | Makes a chain of blocks, with changing committees | `CHOAM` |
| sql-state | Executes the blocks in an SQL database | `SqlStateMachine` |
| delphinius | Relation-based access control in SQL | `Oracle` |
| tron | Finite state machines from enums | `Fsm` |
| model | Puts all of it together in a node | `ProcessDomain` |
| witness-service | Receipts for key events. Experimental | `WitnessBootstrap` |

## The rings

A `Context` places its members on several rings. The digest of a member and the number of the ring give the place on each.
Much of Delos comes from that:

- Each member gossips with its successors on the rings, and watches them
- The **BFT subset** of a digest is the successor of that digest on each ring. It gives the committee for a view, the
  observers of a membership view, and the members that keep a key event log
- All members with the same membership compute the same subset, and none can choose it

How a subset is chosen is in [ADR-0017](adr/0017-member-selection.md).

## The way of a transaction

```mermaid
sequenceDiagram
    participant App as Application
    participant Session as Session (its member)
    participant Committee
    participant All as All members

    App->>Session: submit(transaction)
    Session->>Session: sign
    Session->>Committee: offer, to one member after another
    Committee->>Committee: order (Ethereal)
    Committee->>Committee: make and certify the block
    Committee->>All: block, by gossip
    All->>All: check, store, execute
    All-->>Session: the member of the session executes it too
    Session-->>App: result
```

- There is one chain and one committee at a time. Each member executes every transaction, so more members make a group more
  robust, and not faster.
- The order is the order in the blocks, not of submission.
- A transaction is applied once or not at all. What a caller learns if something goes wrong is described under
  [What a submitted transaction is promised](API_REFERENCE.md#what-a-submitted-transaction-is-promised).
- **Reads** are SQL on the database of the member. They do not go through consensus, and can be behind the newest block.

## Committees

A committee serves for a number of blocks. It then agrees on a view of the membership, the digest of which gives the next
committee. The next members make new keys for this view and hand them in, and a block with these keys ends the old view.
See [choam](../choam/README.md).

A checkpoint block holds the digest of the state at its height. A joining member takes the checkpoint and the blocks above it
from the others, and checks them against the chain of view blocks. See
[ADR-0016](adr/0016-choam-joining-and-catching-up.md).

## The same state everywhere

Members must compute the same state from the same blocks. The modules `h2-deterministic` and `liquibase-modified` are copies
of H2 and Liquibase, changed so that times, random values and generated names come from the block. Row order, and Java code
in the database, are up to the application. See [ADR-0005](adr/0005-deterministic-sql-state.md) and
[sql-state](../sql-state/README.md).

## Failures

`n = 3f+1` members bear `f` faulty ones. In a committee, a quorum is 3 of 4, 4 of 5, 5 of 7, 6 of 8.

| What happens | Effect |
|--------------|--------|
| Up to `f` members of the committee stop or lie | Blocks go on. The faulty members are replaced in a later view |
| More than `f` of the committee stop | No blocks until enough of them are back with their files |
| All members stop | They go on with their chain when started on their own files ([ADR-0019](adr/0019-restart-of-a-stopped-cluster.md)) |
| The network is cut in two | A side with a quorum of the committee can go on. If neither has one, blocks stop. The membership can stop changing, and a person has to decide ([recovery](DISASTER_RECOVERY.md)) |
| More than `f` members lie | No guarantee. The chain can split |

The [threat model](SECURITY_THREAT_MODEL.md) has more.

## Tenants

Small tenants can share one group, with a schema for each and an application that checks who may write where. Tenants
that do not trust each other need a process or container each, with a group of its own.

The first idea was that a host runs child domains for several tenants, in GraalVM isolates, and that those of a tenant on
different hosts form a group. That is unfinished, and work on it has stopped. [Known issues](known-issues.md) says why,
and has more on the two ways above. What there is of it is in [model](../model/README.md) and
[isolates](../isolates/README.md).
