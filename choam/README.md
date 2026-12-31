# CHOAM

_Committee-based State Machine Replication on linear distributed logs_

---

This module provides a CHOAM abstraction for committee management of linear distributed logs. This work is loosely based on ideas from two excellent papers:
- [From Byzantine Consensus to BFT State Machine Replication: A Latency-Optimal Transformation](https://www.researchgate.net/profile/Alysson_Bessani/publication/254037731_From_Byzantine_Consensus_to_BFT_State_Machine_Replication_A_Latency-Optimal_Transformation/links/562f872108ae4742240af924/From-Byzantine-Consensus-to-BFT-State-Machine-Replication-A-Latency-Optimal-Transformation.pdf)
- [From Byzantine Replication to Blockchain: Consensus is only the Beginning](https://arxiv.org/abs/2004.14527)

## Overview

One of the primary goals in Delos is distributed linear ledgers, composed of database DDL/DML command events. These are totally ordered transactions on a shared distributed ledger. This is equivalent to a Kafka event partition, in that this provides an ordered sequence of events - blocks - that all participants process in the same order. This is, unsuprisingly, the definition of _State Machine Replication_.

In Delos, however, the model is more complex than simple UTXO transactions. This module provides a committee selection mechanism that is maintained by signed blocks of batches of fundamental transactions. See [From Byzantine Replication to Blockchain: Consensus is only the Beginning](https://arxiv.org/abs/2004.14527) for discussion of the different types of blocks processed by CHOAM.

CHOAM differs from BFT-SMART in that CHOAM is asynchronous and leaderless. Rather than loosely coupling to a larger consensus as in BFT-SMART, CHOAM is tightly coupled with Ethereal (Aleph-BFT) and uses that subsystem to drive consensus behavior using a more primitive unit than blocks. View changes, checkpoints, and block generation are also leaderless and asynchronous, reusing the same Ethereal consensus model.

## Architecture Position

```mermaid
graph TD
    subgraph APP["APPLICATION LAYER"]
        model["model<br/>(domains)"]
        delphinius["delphinius<br/>(RBAC)"]
    end

    subgraph CONSENSUS["CONSENSUS & STATE LAYER"]
        sqlstate["sql-state<br/>(JDBC)"]
        choam["choam<br/>(SMR)"]:::highlight
        ethereal["ethereal<br/>(Aleph-BFT)"]
    end

    subgraph MEMBERSHIP["MEMBERSHIP & IDENTITY LAYER"]
        fireflies["fireflies<br/>(overlay)"]
        stereotomy["stereotomy<br/>(KERI)"]
    end

    subgraph INFRA["CORE INFRASTRUCTURE LAYER"]
        crypto["crypto<br/>(digest)"]
        memberships["membership<br/>(context)"]
    end

    APP --> CONSENSUS
    CONSENSUS --> MEMBERSHIP
    MEMBERSHIP --> INFRA

    sqlstate --> choam
    choam --> ethereal
    ethereal --> fireflies

    classDef highlight fill:#ffd700,stroke:#333,stroke-width:3px
```

**CHOAM's role**: Brings client transactions to the committee, manages committee rotation, produces signed blocks, handles checkpointing and bootstrapping.

## Design

### Committee-Based State Machine Replication

Not all members make blocks. For each view a **committee** is chosen from the whole membership, and it orders the
transactions and certifies the blocks. All other members receive the blocks, check them and execute them as well.

```mermaid
graph LR
    ViewID["View ID"] -->|"Context.bftSubset"| Committee
    subgraph Members["All members"]
        subgraph Committee["Committee of this view"]
            C1[Member 2]
            C2[Member 5]
            C3[Member 9]
            C4[Member 14]
        end
        Others["The others"]
    end
    Committee -->|"certified blocks"| Others
```

There is one chain with one committee at a time. The committee is the BFT subset of the context for the view ID: the
member that follows the ID on each ring. The next view has another ID, and so another committee. Rotation spreads the
work, but it does not make a group order more transactions: each member executes all of them. See
[ADR-0017](../docs/adr/0017-member-selection.md).

## Block Production

### Pre-Block Processing

Ethereal (Aleph) BFT produces pre-blocks _constantly_. These pre-blocks may not have any transactions at all. Consequently, in quiescence, where no client transactions are being serviced, these pre-blocks are useless and are consequently discarded. They do, however, contribute to the counters that drive View reconfiguration, and they certainly contribute to the liveness guarantees of CHOAM. However, they do not contribute to actual state change events, so they do not produce globally visible CHOAM blocks.

```mermaid
sequenceDiagram
    participant Client
    participant Session as CHOAM Session
    participant Committee as Current Committee
    participant Ethereal as Ethereal Consensus
    participant Block as Block Assembly
    participant Subscribers as Block Subscribers

    Client->>Session: submit(transaction)
    Session->>Committee: route to committee
    Committee->>Ethereal: add to batch

    loop Continuous Pre-Block Production
        Ethereal->>Ethereal: Produce pre-block
        alt Has transactions
            Ethereal->>Block: Assemble CHOAM block
            Block->>Block: Sign with view keys
            Block->>Subscribers: Broadcast via Bounded Epidemic Gossip
            Subscribers->>Subscribers: Execute deterministically
        else Empty (quiescent)
            Ethereal->>Ethereal: Discard (no state change)
        end
    end

    Subscribers->>Session: Execution result
    Session->>Client: Return result
```

### Block Types

CHOAM processes different types of blocks for different purposes:

| Block Type | Purpose | Contains |
|------------|---------|----------|
| **Transaction Block** | Normal state changes | Client transactions, state updates |
| **Assemble Block** | Start view rotation | Consensus view diadem, next committee signal |
| **Reconfiguration Block** | Complete view rotation | View keys from next committee |
| **Checkpoint Block** | State snapshot | HexBloom of the segments of the state |
| **Genesis Block** | Bootstrap new chains | Initial configuration, founding members |

## Views

Views go back to the dawn of group communication with ISIS, HORUS, and various permutations of such. A View's membership is defined by taking the View ID and using this to obtain the successors of that id (digest) across the view's Context Fireflies rings.

### View Identity

The ID of a view is the XOR of:
- The hash of the previous assembly block
- The consensus View HexBloom diadem determined for that assembly

This creates a pseudo-random function of the Digest algorithm byte width. In Delos, this is at minimum 32 bytes, providing an enormous amount of entropy. Granted, this could theoretically be gamed, but would require a 2/3's majority collaboration, so all right-thinking Scotsman will - by design - produce essentially unpredictable block hashes.

```mermaid
graph LR
    PrevBlock[Previous Assembly Block Hash]
    Diadem[Consensus View HexBloom]
    XOR[XOR Operation]
    ViewID[View ID<br/>Digest]
    CommitteeSelection[Committee Selection<br/>Context.bftSubset]

    PrevBlock --> XOR
    Diadem --> XOR
    XOR --> ViewID
    ViewID --> CommitteeSelection

    style ViewID fill:#ffd700
```

**Properties**:
- **Unpredictable**: Cannot predict next view ID without controlling 2/3+ members
- **Verifiable**: All members compute same view ID from same inputs
- **Committee determinism**: View ID determines committee via ring positions

## Asynchronous Joins (View Reconfiguration)

Periodically, CHOAM will change the committee. These committees are selected by the View IDs, as previously described.

### Reconfiguration Protocol

```mermaid
stateDiagram-v2
    [*] --> Operating: Start in View N

    Operating --> Consensus: Determine next view
    Consensus --> Assemble: Produce Assemble block
    Assemble --> BlockProduction: Start block production for View N
    BlockProduction --> AwaitKeys: Await 2f+1 view keys from View N+1

    AwaitKeys --> Reconfigure: Emit Reconfiguration block
    Reconfigure --> Operating: View N+1 begins

    note right of Consensus
        Current committee reaches
        consensus on next view
        using Fireflies membership
    end note

    note right of AwaitKeys
        Next committee members
        generate ephemeral keys
        for View N+1
    end note

    note right of Reconfigure
        Reconfiguration block
        ends View N,
        starts View N+1
    end note
```

### Protocol Steps

1. **Determine consensus View**: Current committee agrees on Fireflies view for next committee
2. **Produce Assemble block**: Assembly block signals next committee to begin Join process
3. **Start block production**: Current view begins producing blocks for View N
4. **Await view keys**: Wait for at least 2/3+1 of next View's members to propose their ephemeral keys
5. **Emit Reconfiguration block**: Finalize view change with next committee's keys, and with a random draw that picks the committee after it

If a member of the current committee is gone from the Fireflies view, the view ends early, and if one of the next committee is, that is chosen again. See [ADR-0017](../docs/adr/0017-member-selection.md).

The block production for each view is blocked until View consensus happens within the current Committee. Once a View has been selected, the Assemble block provides the signal to the joining members of the next committee to start the Join process.

CHOAM uses **ephemeral keys** for each member per view and the Join protocol is the process of collecting these keys from the next View's members and recording these keys in the corresponding Reconfiguration block produced at the end of processing for this view. The emitting of the Reconfiguration block is the end of the current view. The processing of the Reconfiguration block is the beginning of the processing of the next View.

**Key rotation**: View keys are generated per view and **deleted after view change** (by all right-thinking Scotsman) and never reused. A 2/3 + 1 threshold is required for any CHOAM consensus decision.

## Checkpointing and Bootstrapping

CHOAM provides a model for mitigating one of the more serious issues with distributed ledger technology: **Bootstrapping**.

In the production of work, CHOAM will periodically emit special _Checkpoint_ blocks that checkpoint the current state of the chain. When these checkpoints are processed, they eliminate the usefulness of the previous blocks before it that went into creating this checkpoint state and these blocks can be discarded. A member that restarts with its block store executes the blocks since the last checkpoint again, unless its application says how far its own state goes, see `TransactionExecutor.lastExecuted()`. CHOAM keeps the View chain of reconfigurations all the way back to genesis, and it is this chain of reconfiguration blocks that prove the provenance of the Checkpoint and thus the state of the system maintained by the ledger.

### Bootstrap Protocol

```mermaid
sequenceDiagram
    participant New as New Node
    participant Fireflies as Fireflies Membership
    participant Committee as Current Committee
    participant Checkpoint as Checkpoint State
    participant Blocks as Block Stream

    New->>Fireflies: Join membership
    Fireflies->>New: View accepted

    New->>Committee: Request bootstrap
    Committee->>New: Wait for anchor block

    loop Until anchor received
        Committee->>New: Broadcast blocks
    end

    New->>New: Anchor block received

    alt Checkpoint available
        New->>Committee: Gossip for checkpoint state
        Committee->>New: Distributed checkpoint transfer
        New->>New: Restore state from checkpoint
    else No checkpoint
        New->>New: Replay from genesis
    end

    New->>Blocks: Process deferred blocks
    New->>Committee: Ready to participate
```

**Bootstrap steps**:
1. Node joins common broadcast group via Fireflies
2. Special bootstrap process initiated
3. Node waits until a valid block is produced by external consensus
4. This block becomes the "anchor" block for secure bootstrapping
5. If checkpoint available, assemble via gossip (distributed load)
6. Restore state, process deferred blocks
7. Node ready to participate

**Network load distribution**: Checkpoint state assembly is distributed across membership via gossip, rather than punishing particular nodes. Once assembled, the state of the chain is restored, deferred blocks are processed, and the node is ready to participate.

**Archiving**: Full chain state can be gathered and moved to cold storage if desired. There is nothing in Delos that does this.

## Finite State Machine Model

CHOAM is driven from a **Finite State Machine** model using Tron (another module in Delos). This manifests in the pattern of a leaf action driver in the form of _contexts_ that provide the leaf actions the Tron state machines.

### State Machine Components

The FSM model has 3 state maps:

| State Map | Purpose | Implementation |
|-----------|---------|----------------|
| **Mercantile** | Normal operation of the node | [Combine.java](src/main/java/com/hellblazer/delos/choam/fsm/Combine.java) |
| **Earner** | Block production | [Driven.java](src/main/java/com/hellblazer/delos/choam/fsm/Driven.java) |
| **Reconfigure** | View rotation | [Reconfiguration.java](src/main/java/com/hellblazer/delos/choam/fsm/Reconfiguration.java) |

The first block has a protocol of its own: the founders are named in the configuration of each of them, see
[ADR-0020](../docs/adr/0020-named-founders.md).

The view reconfiguration logic provides dynamic rotation of view/committee members based on random cuts across the underlying context membership rings. The committee before draws where they are cut, see [ADR-0017](../docs/adr/0017-member-selection.md). This balances the load across all available members.

## Messaging

### Client Transactions

Client transactions are submitted to the current members of the group using **Point to Point messaging**. The CHOAM session offers a transaction to one committee member after another until its result is there or its time is over. What it does and does not promise is in the [API reference](../docs/API_REFERENCE.md#what-a-submitted-transaction-is-promised).

### Consensus Communication

Consensus block production uses **Ethereal Gossip** and is reused for view changes. In CHOAM, only a small subset of the total membership produces new blocks. Consequently, the other members of the CHOAM must somehow receive these blocks and do so reliably.

### Bounded Epidemic Gossip (BEG)

The CHOAM group (context) uses **Bounded Epidemic Gossip** from the _membership_ module to distribute blocks to all live members. It is best effort, and a member that has missed a block asks others for it. BEG provides:
- **Bounded memory**: A message buffer limited in messages and in bytes. Messages age out
- **Epidemic dissemination**: A new block goes to three others at once, but not to members of the committee that have certified it or one of the last few before it, as they make it themselves (`BlockMakers`). All that have not got it otherwise get it in the rounds
- **Checked blocks**: A member keeps and passes on a block of its present view only if the committee certifies it. The same goes for one at or below its head, which must also be the one in its chain. It cannot tell of a block of a later view. It holds such a block for when it enters that view, and does not pass it on before

The blocks that wait for others below them are limited in number (`maxPendingBlocks`) and to the bytes that the buffer may hold (`maxBufferBytes` of the gossip parameters). Those of later views get at most half of that.

Each member of the committee publishes a block with the certifications it has, so there are several versions of a block. A member says in each exchange how high its chain is (`AppliedHeight`), and is sent no version of a block up to that height. When it has had no new block for five seconds it takes the last one again, to pass it on to members that are behind.

**Liveness guarantee**: As join and recovery synchronization rely upon getting these messages, during periods of no transactions the last block is periodically rebroadcast to ensure joining members can bootstrap.

## API

An application builds a `CHOAM` from `Parameters`, starts it, and submits transactions through `getSession()`. The
[API reference](../docs/API_REFERENCE.md#choam-replicated-state-machines) describes them, with examples that are compiled
as tests. `DynamicTest` shows a whole group in one process, and `DelosNode` in
[local-demo](../examples/local-demo/README.md) a node.

## Configuration Profiles

A `ConfigurationProfile` is a named set of defaults for `Parameters`. It has an effect only if the program builds its
parameters from it. The profile named PRODUCTION is a set of longer time limits and larger buffers, and no statement that
CHOAM is fit for production.

### Available Profiles

| Profile | Purpose | Characteristics |
|---------|---------|-----------------|
| **DEVELOPMENT** | Local development and debugging | Twice the timeouts of PRODUCTION |
| **PRODUCTION** | Groups of 7 to 21 members | Larger buffers, more cycles to synchronize |
| **TEST** | Unit and integration testing | Short timeouts |
| **BYZANTINE_TEST** | Tests with Byzantine members | As TEST, for 4 members |

### Profile Selection

Profiles are selected via system property, environment variable, or programmatic API:

```java
// 1. System property (highest priority)
// JVM arg: -Dchoam.profile=PRODUCTION
var profile = ConfigurationProfile.fromEnvironment();

// 2. Environment variable
// Shell: export CHOAM_PROFILE=PRODUCTION
var profile = ConfigurationProfile.fromEnvironment();

// 3. Programmatic (explicit selection)
var profile = ConfigurationProfile.PRODUCTION;

// 4. Default (no configuration)
// Defaults to TEST
var profile = ConfigurationProfile.fromEnvironment();  // Returns TEST
```

### Using Profiles with Parameters

```java
// Start with profile defaults, then customize
Parameters.Builder builder = Parameters.Builder.from(ConfigurationProfile.PRODUCTION)
    .setCheckpointBlockDelta(100);    // Override specific parameters. This one counts views, not blocks

// Build with runtime parameters
Parameters params = builder.build(runtimeParams);
```

### Profile Timeout Mapping

| Profile | Session Timeout | Sync Cycles | Memory Usage | Pending Blocks |
|---------|-----------------|-------------|--------------|----------------|
| DEVELOPMENT | 120s | 10 | 85% | 1,000 |
| PRODUCTION | 60s | 15 | 90% | 5,000 |
| TEST | 30s | 5 | 80% | 500 |
| BYZANTINE_TEST | 30s | 5 | 80% | 500 |

### Profile Validation

All profiles are validated against Byzantine fault tolerance constraints:

```java
// Validate profile before use (automatic in Parameters.Builder.from())
ProfileValidator.validateOrThrow(profile);

// Or get validation result
var result = ProfileValidator.validate(profile);
if (!result.isValid()) {
    System.err.println("Profile violations: " + result.getViolationSummary());
}
```

### Byzantine Fault Tolerance Helpers

```java
// Calculate maximum Byzantine faults for cluster size
int f = ProfileValidator.maxByzantineFaults(7);  // Returns 2 (7 = 3×2+1)

// Calculate minimum cluster size for fault tolerance
int n = ProfileValidator.minClusterSize(2);  // Returns 7 (for f=2)

// Check if cluster size satisfies tolerance
boolean ok = ProfileValidator.satisfiesByzantineTolerance(7, 2);  // true
```

## Metrics

`MicrometerChoamMetrics` records through Micrometer, under these names among others:

| Name | What |
|------|------|
| `choam.transactions.published`, `.completed`, `.failed`, `.dropped`, `.cancelled` | Transactions |
| `choam.transaction.latency` | From submission to result, as the session sees it |
| `choam.transaction.submit.*` | The outcomes of single offers to a committee member |
| `choam.batch.verification.*` | Verification of BLS signatures in batches |
| `choam.stall.diagnosis.*` | What a member takes for the cause when no blocks come, see [the guide on stalls](../docs/choam/stall-recovery-operator-guide.md) |

Where they go is up to the registry of the application.

## Tests

```bash
./mvnw test -pl choam

# One class
./mvnw test -pl choam -Dtest=DynamicTest
```

They cover joining, view changes, checkpoints, restarts, and members that crash, forge or equivocate. CI leaves out those
tagged `stress` and `performance`. See the [testing guide](../docs/TESTING_GUIDE.md).

## Status

It works in the tests and simulations of this project, and nothing in production uses it. Blocks, votes and stores of
different versions often do not go together, so all members change version at the same time, with new and empty stores. See
[changing the version](../docs/UPGRADE_PROCEDURES.md).

## More

- [Design of CHOAM, ADR-0004](../docs/adr/0004-consensus-design-choam.md)
- [Joining and catching up, ADR-0016](../docs/adr/0016-choam-joining-and-catching-up.md)
- [Restart of a stopped cluster, ADR-0019](../docs/adr/0019-restart-of-a-stopped-cluster.md)
- [A transaction executes once, ADR-0022](../docs/adr/0022-a-transaction-executes-once.md)
- [Architecture](../docs/ARCHITECTURE.md)

## References

### Papers
- [From Byzantine Consensus to BFT State Machine Replication: A Latency-Optimal Transformation](https://www.researchgate.net/profile/Alysson_Bessani/publication/254037731_From_Byzantine_Consensus_to_BFT_State_Machine_Replication_A_Latency-Optimal_Transformation/links/562f872108ae4742240af924/From-Byzantine-Consensus-to-BFT-State-Machine-Replication-A-Latency-Optimal-Transformation.pdf)
- [From Byzantine Replication to Blockchain: Consensus is only the Beginning](https://arxiv.org/abs/2004.14527)

### Source Code
- **Main**: `choam/src/main/java/com/hellblazer/delos/choam/`
- **FSM**: `choam/src/main/java/com/hellblazer/delos/choam/fsm/`
- **Tests**: `choam/src/test/java/com/hellblazer/delos/choam/`
- **Protobuf**: `grpc/src/main/proto/choam.proto`

### Integration Points
- **Ethereal**: Asynchronous consensus (see `ethereal/README.md`)
- **Fireflies**: Membership and overlay (see `fireflies/README.md`)
- **SQL-State**: JDBC-accessible state machines (see `sql-state/README.md`)
- **Tron**: Finite state machine framework
