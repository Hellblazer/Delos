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
reason for. The view stays as it is while too many observers are missing at once (two of four, three of seven, four of ten),
and goes on once one of these is back with its `VoteStore`. If still more were lost it stays for good. See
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
that may still answer stay in the view. The vote also waits until no join has come for 20 rounds and nobody was shunned
for 40 and for `quietTime`, but for 60 rounds and `quietTime` more in all, whatever comes meanwhile. When a member is stable, and if
there are non zero joining/leavings, and the member is an Observer (member of the BFT subset), then a  _Vote_  on 
the new membership view is created and submitted. After the vote is submitted, the member awaits the fast path 
consensus on the membership. A majority of equal votes is confirmed, and a majority of equal confirmations installs the
view, in the gossip round in which it is there. A timer is only for votes that differ or do not come.

#### Shunning

Delos Fireflies also differs from the original Fireflies by enforcing the _shunning_ of members that have failed. In
Delos Fireflies, like Rapid, the failing member is shunned after failing to rebut, and once a view
has left it out it must rejoin the system again.

An accused member has the square of the time to live of a message to answer, in rounds, but at most ten times it, and at
least `rebuttalTime`, 5 seconds by default. Once it is shunned, an observer still does not vote to leave it out before another 40 rounds, and at
least `quietTime`, 2 seconds by default, have passed. Its answer may be on the way. If a view keeps it nevertheless, it has
both times again, as it first has to hear of that view. So a process that is killed keeps its place only if it is back
before both are over. Set `rebuttalTime` higher where a restart or the answers to calls take longer. A dead member is then
kept for as much longer. All members should have the same settings.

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
holds it as well, and gives it the same time. No observer holds a member that the view cannot do without, whatever it has
said. To tell, it counts the other observers that are there: none that it has given up on, that still has to come back, or
that is another run than the view lists. One that does not know what it has voted for refuses, as does one that is in
another view than the member asks for.

When more join at once than the observers have places for (`maxPending`), a member can be let in by one observer while
the others refused it. It then asks them again for the view that it wanted to join. For half of the time to rebut after
the next view is installed, every member that came there from the view it names answers, observer or not.
It does not wait for one that never answers: soon after the first answer that it was let in, it asks all of them anew. Such a
call does not begin the time that a member has to come back in, unless it is accused or was given up on.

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

Note that  _failure_  and  _liveness_  now include understanding the state of consensus membership. A member that
refuses the caller because it has shunned it is accused. One that answers that it is in another view, or still joining,
is not.

This is a crisp definition of  _liveness_  that also matches the functional operation of the protocol. This does mean
that, unlike Rapid, Delos Fireflies cannot (currently) monitor non Fireflies members; Delos requires gossip with
monitored members to ensure liveness. Delos Fireflies view membership maintenance protocol is intimately tied to the
functional use of the system, so this makes perfect sense to me. GRPC can send  _liveness_  pings of its own, but they
are off by default and Delos does not switch them on. What finds a silent member is the time limit of each gossip call.

## Status

It works in the tests and simulations of this project, and nothing in production uses it.

__Current Functionality__

* Byzantine intrusion tolerant secure communications overlay
* Robust, stable, virtually synchronous view membership
* Gossip-based implementation, with a bounded cost for each member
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
on that ring: at once if its host refuses the connection, as when the process is gone. If a call is not answered within
`callTimeout`, the exchange is tried once more on a new connection, as only the old one may be stuck. GRPC does not say
whether a silent host is down or its process hangs. In all cases the member has the same time to rebut. An accused member can rebut; if it does not do so before its rebuttal timer expires, it is shunned, until
it is back with a later note. The next view leaves it out if enough of the observers have shunned it.

A partner whose process answers that it has no such view may be starting, or binding its services again. It has as long
as an accused member has to rebut, across view changes too. If it still says so after that, and its view has said nothing
and made no note meanwhile, it is accused like one that cannot be reached. So a member whose view was stopped while its
process goes on is left out as well. If that happens to too many observers at once, the group waits for them as after a crash of
as many.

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

## Security

- Fewer than a third of the observers of a view may be malicious
- Identifiers are KERI identifiers, and notes, votes and accusations are signed with their keys
- A group that is cut in two does not agree by itself on which side goes on. See the section on a view that cannot change

[ADR-0003](../docs/adr/0003-bft-membership-architecture.md) has the design, [ADR-0023](../docs/adr/0023-observers-confirm-the-votes.md)
the vote on a view, and the [threat model](../docs/SECURITY_THREAT_MODEL.md) what is assumed.

## Tests

```bash
./mvnw test -pl fireflies

# One class
./mvnw test -pl fireflies -Dtest=SwarmTest
```

`SwarmTest` joins a large group, `ChurnTest` joins and stops members in turns, `MtlsTest` runs over real sockets. With
`-Dlarge_tests=true` the groups are larger. See the [testing guide](../docs/TESTING_GUIDE.md).

## Metrics

`MicrometerFireflyMetrics` records through Micrometer. Its names begin with the id of the context, `<context>.ff.`:

| Name | What |
|------|------|
| `ff.view.change`, `ff.joining`, `ff.leaving` | Changes of the view |
| `ff.gossip.accusations`, `ff.gossip.shunned` | Accusations, and gossip refused from shunned members |
| `ff.gossip.rebuttals` | Accused members that answered in time. The log names one that has to again and again |
| `ff.gossip.*`, `ff.update.*`, `ff.join.*`, `ff.seed.*`, `ff.gateway.*`, `ff.redirect.*` | Bytes and times of the messages |

### A view that cannot change (Gauge)

| Metric | Description | Healthy |
|--------|-------------|---------|
| `recordMissingVoters()`, `<context>.ff.view.voters.missing` | Observers that a change of the view waits for in vain | 0 |

A view changes only while enough of its observers take part, and no others take their place. If fewer have been heard
from for longer than any may put off its vote, each member that waits logs a warning with their ids, sets the gauge, and
returns them from `View.getMissingVoters()`. Nobody inside the group can tell whether they are dead or cut off, so a person
has to act: see S-03a in [DISASTER_RECOVERY.md](../docs/DISASTER_RECOVERY.md). Set an alert on this gauge.

## References

- [Fireflies](https://ymsir.com/papers/fireflies-tocs.pdf)
- [Rapid](https://www.usenix.org/system/files/conference/atc18/atc18-suresh.pdf)
- [Self-stabilizing and Byzantine-Tolerant Overlay Network](https://www.cs.huji.ac.il/~dolev/pubs/opodis07-DHR-fulltext.pdf)
- [HEX-BLOOM](https://eprint.iacr.org/2021/773.pdf)
