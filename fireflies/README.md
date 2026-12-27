# Delos Fireflies

_The bioluminescent family of winged beetles model not only the on/off behavior of members, but like Byzantine members
they are also known for their aggressive mimicry in order to dupe and devour related species._

---
Delos Fireflies is fundamentally based on the most excellent
paper [Fireflies: A Secure and Scalable Membership and Gossip Service](https://ymsir.com/papers/fireflies-tocs.pdf).
Fireflies provides the base secure, byzantine intrusion tolerant communications overlay for the rest of the Delos
stack. This implementation relies upon the base  _Context_  and  _Member_  abstraction from the  *membership* module of
Delos.

## Design

The Fireflies implementation in Delos differs significantly from the original paper. The Delos implementation combines
the ideas of the [original Fireflies paper](https://ymsir.com/papers/fireflies-tocs.pdf) as well as the additional ideas
from two most excellent papers:

* [Self-stabilizing and Byzantine-Tolerant Overlay Network](https://www.cs.huji.ac.il/~dolev/pubs/opodis07-DHR-fulltext.pdf)
* [Stable and Consistent Membership at Scale with Rapid](https://www.usenix.org/system/files/conference/atc18/atc18-suresh.pdf)

and synthesizes the three designs into a BFT stable Rapid like membership and secure overlay service.

### Stable, Virtually Synchronous View Membership Service

Delos Fireflies provides a stable, virtually synchronous membership view in much the same fashion as the Rapid paper
describes. Membership is agreed upon across the group and changes only by consensus within the group. This provides an
incredibly stable foundation for utilizing the BFT secure overlay that Fireflies provides.

Members must formally join a context. This is a two phase protocol of first contacting a seed (any one will do) and then
following the redirection to further members of the context to await the next view that includes the joining member. To formally join
a context (cluster) of nodes, the joining member needs to know the complete membership of the context.  This membership 
can be quite large.  Thus, the membership of the view is discovered, rather than returned from the Join prototocol.

The join response the member receives is a Gateway from the
redirect members (the seeding members supplied by the first phase of the Join protocol).
The Gateway of this join contains a hash of the  _crown_  of the view (see view identity below) as well as a tight Bloom
Filter that defines the membership set. This scheme is based off the most excellent
paper [HEX-BLOOM: An Efficient Method for Authenticity and Integrity Verification in Privacy-preserving Computing](https://eprint.iacr.org/2021/773.pdf).
This allows the joining member to precisely validate the membership of the joined View that it quickly acquires via the underlying gossip of the View.

This Join protocol is scalable and reuses the underlying Fireflies state reconcilliation to fill out the remaining
membership using gossip across the membership. After the Join protocol completes, the member gossips normally with peers 
in the same view and participates in view changes. A member will not vote upon a view or accept Seed or Join 
requests until the view it is joining membership has been fully acquired.

### Byzantine Fault Tolerant Join Protocol

Delos Fireflies extends the *Rapid* Join protocol into a BFT form. This fits naturally into the Fireflies model and
relies, of course, on the BFT ring structure of the Fireflies *View* context. When the joining member contacts a seed,
the redirect is to the BFT members of the seed's context, returning what would be the successors of the joining member
in the current context. The joining member must acquire a BFT majority agreement on the *crown* of the joining view and
the membership bloom filter that defines the membership set. This provides Delos Fireflies with a byzantine fault
tolerand and secure Join protocol. Which is pretty cool.

### Gossip Optimized Join

Note that Delos Fireflies does not return all the _SignedNotes_ (Delos Fireflies KERI equivalent of an X509
certificate) of all the members known in a view when responding to the Join. During the Join protocol members may 
not exist in the joining member's context beyond the seed set and cannot be contacted. They are essentially in a
pending state where the joining member is awaiting the state transfer of the these members'  _SignedNotes_ . Upon
obtaining all members' notes the member then computes the  _crown_  of the membership and the view ID is the digest
value of  _crown.compact()_.

Delos Fireflies reuses the  _redirect_  part of the original Fireflies protocol to redirect the joining members to
their correct successors in the current state of the view. The redirected joining member uses this discovery to fill out
it's membership in the context. The underlying gossip state replication provides the state transfer of all the member's
SignedNote state for the view to the joining member. This occurs rather quickly and spreads this rather large plug of
state transfer required by the join of a view across the system, rather than punishing a member or two haphazardly. 
It's also async, schocastic and BFT, which is nice.

### View Consensus Voting
After a member has joined, the member can then participate in the global consensus that determines the view membership
evolution. This process deviates significantly from
the [Rapid paper](https://www.usenix.org/system/files/conference/atc18/atc18-suresh.pdf).  In this implementation, there
is a distinct BFT subset of the View membership that are responsible for Observations - that is, the ballots for changing
a View from mebership set A to membership set B.  This set is chosen using the Context.bftSubset(digest) method and results
in a small number of members Fireflies delegates the view change voting responsibilities.

In response to a number of Joins or Leaves, a vote will be scheduled on each View.  Only the bft membership subset defined by
using the compact hash of the View's HexBloom crown may vote and only their votes are counted across the membership.  This
gives use a byzantine fault tolerant way of cheaply getting trustworthy votes.  When voting occurs, all members count the votes
and change the view accordingly, but only the bft meber subset voted.  Besides being quite secure and highly available, using this
scheme is incredibly cheap as this BFT Subset cardinality is way, way less - in general - than the cardinality of the group.

Votes alone do not change the view. The observers confirm that they have seen a quorum of the votes, and a quorum of these
confirmations changes it. The observers stay the same until the view changes. An observer keeps what it says in a
`VoteStore`. Without one, an observer that starts again does not count until the view has changed, which its restart is a
reason for. The view stays for good if too many observers are lost at once (two of four, three of seven, four of ten). See
[ADR-0023](../docs/adr/0023-observers-confirm-the-votes.md).

In the original Rapid paper, a 3/4+1 consensus is used and Fireflies had that for a while as well.  However, this would
not scale to the extent we would like - e.g. 1,000,000 members.  So using the BFT subset, we're reusing the fundamental
BFT Ring Structure of the Fireflies context  _itself_  which I also find highly satisfying.  So for 1,000,000 members
rather than having 750,000 ballots we can leverage the View Context's rings to compute the BFT subset and get away with
13-42 (depending on pByz one chooses).  This is a dramatic reduction both in state - we don't need 750K ballots to replicate
around to everyone, nor do we need to get them to all agree and count them up.  So the Voting protocol now seems
both secure and efficient.

Only incremental state transfer occurs for existing members during future joins, modulo any state reconcilliation
transfer for joining members. Steady state overhead is bounded and independent of the number of members in the view.
As this is all based on the underlying gossip protocol, and the network bandwidth and compute spread evenly across the system.

### Designed For Stablity

Delos Fireflies leverages the same sort of  __"almost everywhere"__  agreement that  _Rapid_  provides. Rather than
using a clever windowing proxy for stability as Rapid does, Delos reuses the Accusation mechanism of the Fireflies
protocol. Member  _instability_  is defined as existing  _rebuttal timers_  when the vote is proposed. If there are no
rebuttal timers, the View is considered to be in a  _stable_  state for the member. As some member may always be
accused, a member also counts as stable once it has waited for twice the time that an accused member has to answer. Those
that may still answer stay in the view. The vote also waits until no join has come for 100 rounds and nobody was shunned
for 200, but for 300 rounds more in all, whatever comes meanwhile. When a member is stable, and if
there are non zero joining/leavings, and the member is an Observer (member of the BFT subset), then a  _Vote_  on 
the new membership view is created and submitted. After the vote is submitted, the member awaits the fast path 
consensus on the membership.

#### Shunning

Delos Fireflies also differs from the original Fireflies by enforcing the _shunning_ of members that have failed. In
Delos Fireflies, like Rapid, the failing member is shunned after failing to rebut, and once a view
has left it out it must rejoin the system again.

Until then a member that was only silent can come back, as in the original protocol: whoever has shunned it takes it back
with a note for the present view that comes after the one held. Every ten rounds a member asks one of those it has shunned
for silence, in turn, with the `reconcile` call. The two tell each other their notes, and one that hears that the other
has given up on it makes a later note. So the two sides of a partition find each other again once it has healed, if no
view has changed meanwhile. A vote that was cast stands, whoever comes back.

A member whose process has started again joins the view that it is still in. That ends the shunning too, as often as it
starts again. From the first call it has the time that an accused member has to rebut, `rebuttalTime` or the rounds,
whichever is longer, and an observer answers in the first half of it. Once the member is in, it makes a later note, which
ends that time. Halfway it is asked whether it is in. If it is not back at the end it is shunned for its silence, and is
held until the next view, or until it is heard after all. An observer that has already said that the member is to leave
holds it as well. No observer holds a member that the view cannot do without. One that does not know what it has voted for
refuses, as does one that is in another view than the member asks for.

The member goes on in the old view only if so many observers take it back, within a quarter of that time, that the rest
cannot leave it out: 3 of 4, or 2 of the other 3 if it is an observer itself. It can still be voted out afterwards,
as any member can: with a faulty observer among them while somebody else joins, or if others shun it for what it did.
`View.votedOut()` tells the application.

A member that is slow for good, and answers each time after it was shunned, is taken back each time. It is removed only if
the others vote on it before it does.

One that was shunned with `shun(Digest)`, for what it did, stays shunned until a view leaves it out. Only these are
reported to the `ByzantineIntelligenceCoordinator`.

#### Amplification

Delos also implements the same  _amplification_  strategy of Rapid. When a member fails to rebut an accusation, the
member is now _shunned_ and will not be responded to. All members that witness the failing member that are assigned as
monitors of the failing member will issue  __additional__  Accusations if they have not already done so. This positive
feedback reinforces the consensus decision that the member is dead, Jim, and drives the system to a common decision
quite quickly.

## View Identity

Views are membership groups and are identified by a hash (32 bytes by default). The  _crown_  of a View in Delos
Fireflies is a HexBloom (see the cryptography module) and is defined by the set of digest IDs of the total membership
XORd together. The  _identity_  of the view is the public rehashing of the crowns of the HexBloom. This final rehashing
of the crown becomes the View ID. The integration of HexBloom into the calculation of the view id ensures that
individual membership identities are authenticated in aggregate simply and compactly and validated with a strong binding
through rehashing to produce the view identifier. Group membership is strongly bound to the  _identifier_  of the View.
When the group membership set changes - i.e. members joining or leaving - the view identifier also changes.

A later view with the same members has the same identifier. Between members the messages name the  _place_  of the view
instead, a digest of the views of the group up to this one.

## Liveness, Failure Detection and Monitoring

Unlike other popular solutions, Delos Fireflies does not have a separate monitoring  _ping_  failure detection
protocol. For example, the Fireflies papers and Rapid both use a separate monitoring  _ping_  for failure detection.
Delos Fireflies depends on the continual gossip with partners and thus the monitored member is also the member gossiped
with. Delos Fireflies combines these two logical operations into one. Therefore, a member is considered  _live_  if
they can complete gossip communication without failure or exception.

Note that  _failure_  and  _liveness_  now include understanding the state of consensus membership. Members that are not
in the same view do not communicate with each other and will treat this as a failure and thus accuse
appropriately. Likewise when a member is shunned, or the receiving member is in the process of joining a view.

This is a crisp definition of  _liveness_  that also matches the functional operation of the protocol. This does mean
that, unlike Rapid, Delos Fireflies cannot (currently) monitor non Fireflies members; Delos requires gossip with
monitored members to ensure liveness. Delos Fireflies view membership maintenance protocol is intimately tied to the
functional use of the system, so this makes perfect sense to me. Also, Delos Fireflies operates over GRPC, which itself
does  _liveness_  pings, etc. So Delos Fireflies merely leverages this existing communications infrastructure to elide
the necessity of a separate monitoring protocol.

## Current Limitations

The Fireflies module is functionally complete. Full bootstrap and join integration with Thoth is complete and tested.

## Status

Delos Fireflies is functionally complete and production-ready. As of January 2026, the module has undergone comprehensive
remediation addressing 109 issues across 4 phases: critical production blockers, security hardening, architectural
decomposition, and comprehensive testing. Full test suite added including Byzantine behavior, network partition, race
condition, resource exhaustion, and recovery mechanism tests.

__Current Functionality__

* Byzantine intrusion tolerant secure communications overlay
* Robust, stable, virtually synchronous view membership
* Incredibly cheap, highly scalable gossip-based implementation
* PKI integration
    * Pluggable authentication. KERI-based authorization as well as simple, trad CA authentication.
    * Node identity, validation, and key management managed via Stereotomy Identifiers
* Certificate key rotation
    * provided by Stereotomy key rotation facilities
* Identity bootstrapping
    * provided by Gorgoneion module
* Full generalization of key algorithms, hash and signing algorthm, etc
    * provided by Stereotomy and the crypto utils

## Public API Reference

### `View`

`fireflies/src/main/java/com/hellblazer/delos/fireflies/View.java`: one member's part in a Fireflies context. It is the
class an application builds and starts.

* `start(CompletableFuture<Void> onJoin, Duration gossip, List<Seed> seeds)` - join through the seeds, or bootstrap a
  new cluster if the list is empty, and start gossip. Also `start(Runnable, Duration, List<Seed>)`
* `stop()` - stop gossip and monitoring. A stopped View does not start again
* `register(String key, Consumer<ViewChange> listener)` / `deregister(Consumer<ViewChange>)` - be told of view changes
* `votedOut()` - a future that completes when the others have voted this member out of the view. It comes back only with
  a new View
* `getContext()` - the `DynamicContext<View.Participant>` holding the current membership
* `getNodeId()`, `getNode()` - this member
* `getCurrentViewId()` - identifier of the current view as last announced to listeners, or the bootstrap identifier
  before the first view
* `getAccusedMembers()`, `getShunnedMembers()`, `getBannedMembers()`, `shun(Digest)` - members under accusation, shunned,
  or shunned for what they did

`View.Seed` is an identifier and an endpoint. `View.Participant` is a member as the View knows it, and `View.Node` is
the participant that is this node.

### Internal classes

`Binding` (package private) is the joining side of the join protocol: it seeds through a `Seed`, is redirected to the
members that can admit it, and waits for them to agree on the view. `ViewManagement` holds the joins and leaves and
runs the vote that installs the next view. Applications call neither.

### Gossip, liveness and failure detection

There is no separate failure detector. On each gossip round a View gossips with its successor on each ring, through
the RPC interface `com.hellblazer.delos.fireflies.comm.gossip.Fireflies`. A partner that cannot be reached is accused
on that ring. An accused member can rebut; if it does not do so before its rebuttal timer expires, it is shunned, until
it is back with a later note. The next view leaves it out if enough of the observers have shunned it.

### `Context<Member>`

`memberships/src/main/java/com/hellblazer/delos/context/Context.java`: the members arranged on rings.

* `getId()` - context identifier
* `allMembers()` - every member, offline and active
* `bftSubset(Digest)` - the successors of a point on every ring
* `getRingCount()`, `toleranceLevel()`, `majority()` - the sizes that follow from cardinality, bias and
  `getProbabilityByzantine()`

## Usage Examples

A node takes part in a Fireflies context through a `View`
(`com.hellblazer.delos.fireflies.View`). `com.hellblazer.delos.fireflies.comm.gossip.Fireflies` is the RPC interface
Views use to gossip with each other; applications do not call it.

The examples run four members in one process over `LocalServer` routers, with an in-memory key store and KERL. A
deployment supplies its own router, identity and KERL. `ProcessDomain` in the `model` module wires a `View` into a
running process.

### 1. Build a View for each member

```java
// Shared by the whole cluster
var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, new SecureRandom());
var parameters = Parameters.newBuilder().build(); // com.hellblazer.delos.fireflies.Parameters
var network = UUID.randomUUID().toString();

var identities = new ArrayList<ControlledIdentifier<SelfAddressingIdentifier>>();
var routers = new ArrayList<Router>();
var views = new ArrayList<View>();
for (var i = 0; i < 4; i++) {
    ControlledIdentifier<SelfAddressingIdentifier> identity = stereotomy.newIdentifier();
    var member = new ControlledIdentifierMember(identity);
    var router = new LocalServer(network, member).router(ServerConnectionCache.newBuilder());
    router.start();
    DynamicContext<View.Participant> context = DynamicContext.<View.Participant>newBuilder()
                                                             .setpByz(0.1)        // probability of a Byzantine member
                                                             .setCardinality(4)   // expected cluster size
                                                             .build();
    var view = new View(context, member, "0",        // the endpoint other members reach this one at
                        EventValidation.NONE, Verifiers.from(kerl), router, parameters,
                        DigestAlgorithm.DEFAULT, null); // no metrics
    identities.add(identity);
    routers.add(router);
    views.add(view);
}
```

A second constructor takes a separate `gateway` router for join requests, after `parameters`.

### 2. Listen for view changes

Register before starting to receive the first view. Listeners are called on virtual threads.

```java
views.forEach(view -> view.register("app", viewChange -> {
    System.out.println("View " + viewChange.diadem() + ": " + viewChange.context().size() + " members, joined "
                       + viewChange.joining() + ", left " + viewChange.leaving());
}));
```

A member that did not answer in time, or was shunned, is voted out by the others. It then stays in its last view and
takes no more part, until the application joins with a new View. In a `ProcessDomain` the View is `getFoundation()`,
and its domain has to be made anew as well.

```java
views.forEach(view -> view.votedOut().thenAccept(last -> {
    System.out.println(view.getNodeId() + " was voted out of view " + last);
    view.stop(); // then join with a new View
}));
```

It is told by the others when it gossips with them. If it is away until they have changed the view once more, it does
not hear of it.

### 3. Start: bootstrap the first member, join the others

A View started with no seeds bootstraps a new cluster. The others are given at least one `View.Seed`, the identifier
and endpoint of a member already in it. The future completes when the View has joined.

```java
var gossip = Duration.ofMillis(5);
var bootstrapped = new CompletableFuture<Void>();
views.getFirst().start(bootstrapped, gossip, List.of());
bootstrapped.get(30, TimeUnit.SECONDS);

var seeds = List.of(new View.Seed(identities.getFirst().getIdentifier(), "0"));
var joined = views.stream().skip(1).map(view -> {
    var done = new CompletableFuture<Void>();
    view.start(done, gossip, seeds);      // start(Runnable, Duration, List<Seed>) takes a callback instead
    return done;
}).toArray(CompletableFuture[]::new);
CompletableFuture.allOf(joined).get(30, TimeUnit.SECONDS);
```

### 4. Inspect the membership, then stop

Voting on view changes, accusation and rebuttal happen inside the View. An application sees the results as view
changes, and can ask who is accused or shunned.

```java
var view = views.getFirst();
var context = view.getContext();
System.out.println("Members: " + context.allMembers().count() + ", active: " + context.activeCount());
var other = views.get(1).getNodeId();
System.out.println("Is " + other + " active? " + context.isActive(other));
System.out.println("Accused: " + view.getAccusedMembers().count() + ", shunned: " + view.getShunnedMembers());

views.forEach(View::stop);
routers.forEach(router -> router.close(Duration.ZERO));
```

## Performance Characteristics

### Gossip Overhead
- **Bounded per member**: `O(fanout × gossip_interval)`
- **Default**: fanout=4, interval=500ms → ~2-4KB/sec per member
- **Tuning**: Adjust fanout and interval for network conditions

### View Stability
- **Convergence time**: Typically 1-2 gossip rounds (~1-2 seconds)
- **Stability**: Once stable, remains stable unless failures occur
- **Rebuttal window**: ~5-30 seconds (configurable)

### Join Latency
- **Two-phase**: ~2 gossip rounds + membership discovery
- **Typical**: 2-5 seconds depending on network
- **Bottleneck**: Member state transfer via gossip (parallel load)

### Failure Detection
- **Time to detect**: Adaptive phi-accrual, typically 5-30 seconds
- **False positives**: Tunable; default <1% in stable conditions
- **Network partitions**: Detected as Byzantine failures

### Scalability
- **BFT voting subset**: O(log n) to O(n^1/3) members
- **Gossip ring**: O(n) but each member gossips with O(fanout) peers
- **Memory**: O(n) for membership, O(log n) for voting subset
- **Tested**: 100+ member groups, 1000+ member groups

## Security and Threat Model

**See**: [ADR-0003: BFT Membership Architecture](../docs/adr/0003-bft-membership-architecture.md) for comprehensive threat model and security guarantees.

**Quick Reference**:
- **Byzantine Tolerance**: f < n/3 malicious members
- **Membership Agreement**: Synchronized across all honest members
- **Identity Binding**: KERI-based identifiers prevent spoofing
- **Message Authentication**: Digital signatures on all state
- **Network Isolation**: Partitioned groups detected as they are in different views

## Testing and Validation

**See Also**: [docs/TESTING_GUIDE.md](../docs/TESTING_GUIDE.md) - Comprehensive testing patterns, Byzantine fault injection, deterministic testing, and best practices.

**Test Suite Location**: `fireflies/src/test/java/com/hellblazer/delos/fireflies/`

**Test Coverage** (109+ tests):
- **Functionality**: Joins, leaves, votes, gossip, membership discovery
- **Byzantine Behavior**: Malicious members, message forgery, coordinated attacks
- **Network Partitions**: Split groups, partition healing, Byzantine isolation
- **Race Conditions**: Concurrent joins, leaves, view changes
- **Resource Exhaustion**: Memory limits, connection handling, garbage collection
- **Recovery**: Failure recovery, view reconciliation, shunning/rejoin
- **Determinism**: Seeded randomness, time control, reproducible behavior

**Running Tests**:
```bash
# All fireflies tests (fast mode)
./mvnw test -pl fireflies

# Specific test class
./mvnw test -pl fireflies -Dtest=ByzantineScenarioTest

# Large-scale tests (thorough mode)
./mvnw test -pl fireflies -Dlarge_tests=true

# All cluster tests with Byzantine members
./mvnw test -pl fireflies -Dtest="*ByzantineTest"
```

**Canary Tests** (Integration Health):
- `ChurnTest`: Continuous joins/leaves with concurrent failures
- `SwarmTest`: Large group (100+) membership stabilization
- `E2ETest`: End-to-end protocol from bootstrap through consensus

**Test Infrastructure**:
- **GorgoneionBftTestHelpers**: Fault injection framework for Byzantine behavior
- **TestContext**: Cluster formation and lifecycle management
- **SeededSecureRandom**: Deterministic randomness for reproducible tests
- **Clock.fixed()**: Time control for timing-dependent operations

## Metrics

Fireflies exposes operational metrics via Dropwizard Metrics (Codahale Metrics), available at the metrics endpoint.

### Core Implementation

Actual metrics are defined in `FireflyMetrics` interface and tracked via Meters (counters), Timers, and Histograms:

**Source**: `fireflies/src/main/java/com/hellblazer/delos/fireflies/FireflyMetrics.java`

### Membership Events (Meter - tracks counts)

| Metric | Description | Healthy |
|--------|-------------|---------|
| `joins()` | Total join operations | Increases with member additions |
| `leaves()` | Total leave operations | Increases with member removals |
| `viewChanges()` | Total view change events | 0-1 per hour (stable) |
| `accusations()` | Total accusations (failure detections) | < 1 per 5 minutes |
| `shunnedGossip()` | Gossip messages from shunned members | ~0 (indicates Byzantine behavior if > 0) |

### A view that cannot change (Gauge)

| Metric | Description | Healthy |
|--------|-------------|---------|
| `recordMissingVoters()`, `<context>.ff.view.voters.missing` | Observers that a change of the view waits for in vain | 0 |

A view changes only while enough of its observers take part, and no others take their place. If fewer have been heard
from for longer than any may put off its vote, each member that waits logs a warning with their ids, sets the gauge, and
returns them from `View.getMissingVoters()`. Nobody inside the group can tell whether they are dead or cut off, so a person
has to act: see S-03a in [DISASTER_RECOVERY.md](../docs/DISASTER_RECOVERY.md). Set an alert on this gauge.

### Message Activity (Histogram - tracks counts/sizes)

| Metric | Description | Purpose |
|--------|-------------|---------|
| `inboundGossip()`, `outboundGossip()` | Gossip message sizes | Network bandwidth analysis |
| `inboundJoin()`, `outboundJoin()` | Join operation sizes | Protocol efficiency |
| `inboundUpdate()`, `outboundUpdate()` | Update message sizes | View update efficiency |
| `inboundRedirect()`, `outboundRedirect()` | Redirect message sizes | Join path analysis |
| `inboundSeed()`, `outboundSeed()` | Seed message sizes | Bootstrap efficiency |
| `inboundGateway()`, `outboundGateway()` | Gateway message sizes | External communication |

### Timing Metrics (Timer - tracks latency)

| Metric | Description | Healthy Range |
|--------|-------------|---|
| `inboundGossipDuration()` | Inbound gossip processing time | p95 < 100ms |
| `inboundJoinDuration()` | Inbound join processing time | p95 < 500ms |
| `inboundSeedDuration()` | Inbound seed processing time | p95 < 100ms |
| `inboundUpdateTimer()` | Inbound update processing time | p95 < 100ms |
| `joinDuration()` | Total join operation time | p95 < 5s |
| `seedDuration()` | Total seed operation time | p95 < 500ms |
| `outboundUpdateTimer()` | Outbound update processing time | p95 < 50ms |

### Response Metrics (Histogram - tracks payload sizes)

| Metric | Description |
|--------|-------------|
| `gossipReply()`, `gossipResponse()` | Gossip response payload sizes |
| `notes()` | Notes exchanged |
| `filteredNotes()` | Filtered notes (after filtering invalid) |

### Performance Characteristics

**Gossip Protocol:**
- Expected message latency (p95): < 100-500ms depending on network
- Join protocol: 500ms - 5 seconds depending on network latency
- View change: < 1 second if network is healthy

**Monitoring:**
- Access metrics via `/metrics` HTTP endpoint
- Integrate with Prometheus for time-series analysis
- Set alerts on Meter rates exceeding expected churn rates
- Monitor Timer percentiles (p95, p99) for latency degradation

### Notes on Metric Availability

**Status**: Metrics interfaces defined and integrated; Prometheus export layer available via metrics endpoint

**Limitations**:
- No pre-aggregated "view_size", "members_stable_count" gauges (derive from membership context)
- Metric names follow Dropwizard conventions (method names), not Prometheus conventions
- Requires integration with Prometheus metrics exporter for dashboard display

### Related Guides

- Monitoring Guide: [../docs/MONITORING_GUIDE.md](../docs/MONITORING_GUIDE.md)
- Troubleshooting Guide: [../docs/TROUBLESHOOTING_GUIDE.md](../docs/TROUBLESHOOTING_GUIDE.md)
- ADR-0003: [../docs/adr/0003-bft-membership-architecture.md](../docs/adr/0003-bft-membership-architecture.md)

## References

- **Design Papers**:
  - Fireflies: https://ymsir.com/papers/fireflies-tocs.pdf
  - Rapid: https://www.usenix.org/system/files/conference/atc18/atc18-suresh.pdf
  - DHR: https://www.cs.huji.ac.il/~dolev/pubs/opodis07-DHR-fulltext.pdf
  - HexBloom: https://eprint.iacr.org/2021/773.pdf

- **Related ADRs**:
  - ADR-0003: BFT Membership Architecture
  - ADR-0002: KERI Implementation (Stereotomy)
  - ADR-0003: BFT Membership

- **Source Code**:
  - Main: `fireflies/src/main/java/com/hellblazer/delos/fireflies/`
  - Tests: `fireflies/src/test/java/com/hellblazer/delos/fireflies/`
  - Protocol Buffers: `grpc/src/main/proto/fireflies.proto`

- **Integration Points**:
  - Stereotomy: Identity and key management
  - Ethereal: Consensus layer (built on Fireflies)
  - Choam: State machine replication
  - Thoth: Distributed hash table for member discovery
