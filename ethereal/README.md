# Delos Ethereal

Ethereal is the consensus module of Delos. It implements the Aleph-BFT protocol from the most excellent paper
[Aleph: Efficient Atomic Broadcast in Asynchronous Networks with Byzantine Nodes](https://arxiv.org/abs/1908.05156).
The code is loosely based on the Aleph Zero Foundation's proof of concept in Golang,
[consensus-go](https://github.com/aleph-zero-foundation/consensus-go).

Applications normally do not use it directly. [CHOAM](../choam/README.md) runs an instance for each view of its committee
and makes blocks from what it orders.

## How it works

Each member keeps making _units_. A unit carries some data and names units of other members as its parents, so the units
form a directed acyclic graph (DAG). There is no leader: all members make units at the same time.

```mermaid
graph BT
    subgraph L0["Level 0"]
        U0A["Alice"]
        U0B["Bob"]
        U0C["Carol"]
        U0D["Dave"]
    end
    subgraph L1["Level 1"]
        U1A["Alice"]
        U1B["Bob"]
        U1C["Carol"]
        U1D["Dave"]
    end
    U1A --> U0A & U0B & U0C
    U1B --> U0A & U0B & U0D
    U1C --> U0B & U0C & U0D
    U1D --> U0A & U0C & U0D
```

- A unit reaches the next level once it has parents from a quorum of the members at the level before.
- Units are spread by gossip (`ChRbcGossip`), with votes that keep a member from showing different units to different
  members. The votes are signed separately, see [ADR-0015](../docs/adr/0015-ethereal-separately-signed-votes.md).
- Members also send what they make to all at once, and gossip brings what was lost on the way. As the members of a new
  instance do not start at the same moment, the first round of gossip takes 20 ms, and each one after it twice as long,
  until a round is as long as it otherwise would be.
- For each level the members agree on one unit, the timing unit. It orders all units below it that are not ordered yet.
  Each member computes this from its own copy of the graph.
- The levels are grouped into _epochs_. An instance ends after a set number of epochs. A member holds the latest epochs
  only, so one that is further behind than that has to catch up some other way
  ([ADR-0016](../docs/adr/0016-choam-joining-and-catching-up.md)).

The ordering tolerates `f` Byzantine members of `3f+1`, and makes no assumption about timing. The members can have more
than one unit in flight: see [ADR-0014](../docs/adr/0014-ethereal-three-unit-window.md). The random choice in a vote comes
from values that the members sign, see [ADR-0021](../docs/adr/0021-ethereal-vote-with-member-values.md).

A member that writes its part to a `ConsensusLog` goes on after a restart without contradicting what it said before, see
[ADR-0019](../docs/adr/0019-restart-of-a-stopped-cluster.md).

## API

| Class | Use |
|-------|-----|
| `Ethereal` | One member's part in one instance. Built from a `Config`, a `DataSource` and a consumer of the ordered data |
| `Config` | The settings: number of members, own index, signer, epoch length, number of epochs |
| `DataSource` | Asked for the data of each unit that this member makes |
| `Processor` | The gossip side, given to `ChRbcGossip` in `memberships` |
| `ConsensusLog`, `FileConsensusLog` | Where a member keeps what it needs after a restart |

There is no call that submits one item and returns its position. Data goes in through the `DataSource`, and comes out in
order at the consumer. See the [API reference](../docs/API_REFERENCE.md#ethereal-byzantine-consensus) and, for a whole
example, `EtherealTest`.

`EtherealMetrics` in `memberships/comm` counts units, rounds and gossip through Micrometer.

## Tests

```bash
./mvnw test -pl ethereal
```

They include equivocating, silent, lagging and restarted members. There are no throughput or latency figures to quote:
`EtherealPerformanceBaselineTest` measures one machine, in one process.
