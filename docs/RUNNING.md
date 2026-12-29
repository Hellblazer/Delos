# Running Delos

Delos is a set of Java libraries. There is no server to install: no package, no configuration file, no service and no
administration tool. An application puts the modules together and runs them in its own process.

It is a hobby project. Nobody runs it in production, and the project makes no statement about load, latency, sizes or
availability.

## The demo node

The one program that comes with it is `DelosNode` in [examples/local-demo](../examples/local-demo/README.md). It runs a
Fireflies member and a CHOAM node in a container, and Docker Compose starts a group of them:

```bash
./mvnw package -Pdocker -pl examples/local-demo -am -DskipTests
cd examples/local-demo
docker compose up -d
```

It is set by environment variables that begin with `DELOS_`, listed in its README. The bootstrap node answers on

| Address | What |
|---------|------|
| `localhost:8080/health` | `UP` or `DOWN` |
| `localhost:8080/chain?height=n` | The height of its chain, and the hash of block `n` |
| `localhost:9090/metrics` | Prometheus format. The node does not register the metrics of the modules here yet, so there is next to nothing in it |

## Your own node

`ProcessDomain` in [model](../model/README.md) ties the modules together: identity, membership, consensus, the SQL state
machine, the DHT of key logs and access control. `DomainTest` starts a group of them. To use less than that, begin with the
examples in the [API reference](API_REFERENCE.md), which are compiled as tests.

What to know before:

- **Members.** A group of `3f+1` members bears `f` that fail or lie: 4 bear one, 7 bear two.
- **Founders.** The members that make the first block are named in the configuration of each of them, with the same
  settings and the same data ([ADR-0020](adr/0020-named-founders.md)).
  There have to be more of them than the tolerance of the context, or nobody can join later: a member believes only what
  more members say than can be faulty, and at first the founders alone have the chain. Only members that are there from
  the start, before the second checkpoint, can do without. The tolerance follows from the
  bias, the byzantine probability and the number of members, and CHOAM uses the context of the Fireflies view. For 100
  members and a probability of 0.1 it is 4, so four founders are too few.
- **Many members that join at once.** A member keeps up to `maxPending` of them waiting (Fireflies `Parameters`, 200
  by default) and refuses the others, which then ask again. Set it to at least the number that join together.
  The first member of a group waits for as many others as the bias of its context (3 by default) before it lets
  any of them in, and does not start with a smaller `maxPending`.
- **Identity and TLS.** Members prove who they are with KERI identifiers, and make their certificates from them. There is
  no certificate authority to set up. See [stereotomy](../stereotomy/README.md).
- **Clocks.** Gorgoneion compares the time in a credential with its own, and allows a difference of 5 seconds unless
  `Parameters` says otherwise. Consensus does not depend on clocks.
- **Stores.** Beside the block store of a member there is a directory with the suffix `.consensus`. Move, keep or delete
  the two together. It holds private keys that are not encrypted. Never put back an older copy
  ([ADR-0019](adr/0019-restart-of-a-stopped-cluster.md)).
- **Settings.** They are in `Parameters` of each module, whose Javadoc says what each does. For CHOAM there are sets of
  defaults, see [configuration profiles](../choam/README.md#configuration-profiles).
- **Metrics.** The modules record through Micrometer, if they are given a registry. The names are in their READMEs.
- **Versions.** All members run the same build. See [changing the version](UPGRADE_PROCEDURES.md).

## When something is wrong

| | |
|---|---|
| No new blocks | [Stalls in CHOAM](choam/stall-recovery-operator-guide.md) |
| The log says `The view cannot change` | [A group that has lost too many voters](DISASTER_RECOVERY.md) |
| A member is lost, or its files are | [Recovery](DISASTER_RECOVERY.md) |
| A group does not form | [Forming a new chain](UPGRADE_PROCEDURES.md#forming-a-new-chain) |
| Something that is known not to work | [Known issues](known-issues.md) |
