# Delos API Reference

**Public API catalog for building applications on Delos**

**Audience**: Application developers
**Sections**: 30+ core APIs organized by module
**Cross-references**: Module READMEs and test examples

---

## Overview

This document catalogs the primary public APIs for building applications on Delos. Most application development flows through a small set of core interfaces. This reference provides method signatures, parameters, and usage examples.

For complete implementation details, see the individual module READMEs linked throughout.

**Related**: [ARCHITECTURE.md](ARCHITECTURE.md), [IDE_SETUP.md](IDE_SETUP.md)

---

## CHOAM: Replicated State Machines

**Module**: `choam` | **Package**: `com.hellblazer.delos.choam`
**Purpose**: Committee-based consensus for replicated state machines

### CHOAM and Parameters

**Class**: `com.hellblazer.delos.choam.CHOAM`, configured by `com.hellblazer.delos.choam.Parameters`
**Purpose**: Configure and create a CHOAM state machine replication instance

**Key Methods**:
```java
// com.hellblazer.delos.choam.Parameters: protocol settings, then this node's runtime
static Parameters.Builder newBuilder()
Digest settings(Function<Map<Digest, Join>, List<Transaction>> genesisData)
    // Of what the genesis block is made from. Call it once all else is set
Builder setFounding(Founding founding)
    // Who forms the genesis block. The founders need it, any other member may have it
Builder setGenesisViewId(Digest id)
    // The digest of the founding, for a member that is not a founder and has only that
Builder setMvBuilder(MvStoreBuilder store)
    // Where the blocks are kept. A founder needs a file
Builder setGossipDuration(Duration duration)
    // Of the broadcast of blocks. Default 1 second. The ordering has its own in ProducerParameters, default 100 ms. In a
    // round of that a member gossips once with each of the others, so n members gossip n(n - 1) times a round
Builder setSubmitTimeout(Duration timeout)
    // Default 30 seconds
Builder setProducer(ProducerParameters producer)
    // Batching: setMaxBatchByteSize (default 2 MB), setMaxBatchCount
    // (default 10,000), setBatchInterval (default 100 ms).
    // getEthereal().setSlowestPace(Duration): members rest while there is nothing to order. Default 1 second, 0 for
    // members that do not. Writes do not wait for it, but the next view does, and so a member that joins, a checkpoint
    // and a change of the committee: about a minute in an idle group, and up to two for a member that is lost.
    // setFastestPace(Duration): the least time between two units of a member. Default 10 ms. One that more members are
    // ahead of than may be faulty does not wait for it
Parameters build(RuntimeParameters runtime)

// Parameters.RuntimeParameters.newBuilder()
Builder setContext(Context<? extends Member> context)   // membership
Builder setMember(SigningMember member)                 // this node
Builder setCommunications(Router router)
Builder setProcessor(TransactionExecutor processor)     // required: executes the log
Builder setRestorer(BiConsumer<HashedBlock, CheckpointState> restorer)  // required
Builder setCheckpointer(Function<ULong, File> checkpointer)
Builder setGenesisData(Function<Map<Digest, Join>, List<Transaction>> genesis)
RuntimeParameters build()

// com.hellblazer.delos.choam.Founding
Founding(List<Digest> founders, Digest settings, Digest nonce)
    // 4, 5, 7, 8, ... members (3f + 1 or 3f + 2). The nonce tells one founding by them from the next
Digest digest(DigestAlgorithm algorithm)
    // The id of the genesis view

// com.hellblazer.delos.choam.CHOAM
CHOAM(Parameters params)
void start()
void stop()
boolean active()
    // true once this node is operational and administers the current committee
Session getSession()
void rotateViewKeys(ViewChange change)
    // Call for every membership view change
```

**Properties**:
- **Configuration**: Fixed once the Parameters are built
- **Stateful**: start() must be called before submitting

**Guarantees**:
- Transactions are ordered consistently across all replicas
- All correct replicas reach same state
- Byzantine nodes tolerated (up to f < n/3)

**Integration Notes**:
- Typically created during application startup
- Context must be initialized first (Fireflies membership)
- The state machine's checkpoint directory should be durable storage
- The founders are named before the group starts, so their identities have to exist by then. All of them have to be there
  until the genesis is formed. If one is lost for good before that, start again with another founding
- A founder signs nothing if its block store has no file, or if its settings or genesis data are not those of the
  founding. The log says which

**Example** (the whole sequence is in [Pattern: Initialize Cluster](#pattern-initialize-cluster)). The View
refuses a context with a bias below 3, the default of the builder. All members of a group need the same bias, and
the first view needs as many members as the context has rings, four or more.

<!-- example: choam -->
```java
var params = Parameters.newBuilder().setMvBuilder(store); // a founder needs a store that outlives it
params.getProducer().ethereal().setSigner(member); // the key this node signs consensus units with

// Who forms the first block: at least four members. Set it last, as it names the other settings and the genesis data.
// The nonce tells one group of these members from the next. Work this out once for a group that is to last, and give
// every node that one: see Founding.toProto and Founding.from
params.setFounding(new Founding(founders, params.settings(joins -> genesis), nonce));

var choam = new CHOAM(params.build(Parameters.RuntimeParameters.newBuilder()
                                                              .setContext(context)   // view.getContext()
                                                              .setMember(member)
                                                              .setCommunications(router)
                                                              .setProcessor(state.getExecutor()) // SqlStateMachine
                                                              .setRestorer(state.getBootstrapper())
                                                              .setCheckpointer(state.getCheckpointer())
                                                              .setGenesisData(joins -> genesis) // List<Transaction>
                                                              .build()));
// CHOAM learns the membership from the View's view changes: register before view.start
view.register("choam", choam::rotateViewKeys);
choam.start();

// Use it (via Session - see below)
```

---

### Session

**Class**: `com.hellblazer.delos.choam.Session`
**Purpose**: Submit transactions to consensus

**Key Methods**:
```java
<T> CompletableFuture<T> submit(Message transaction, Duration timeout) throws InvalidTransaction
    // Sign the message as a transaction of this node and submit it.
    // Completes with the executor's result once committed and executed.
    // A null timeout means the configured submit timeout
<T> CompletableFuture<T> submit(Message transaction, int retries, Duration timeout) throws InvalidTransaction
    // On any failure, a timeout included, submit again up to retries times, each time as a new
    // transaction. The timeout applies to each attempt, and an earlier attempt may still commit.
    // A submission that cannot be built (no view yet) throws IllegalStateException here,
    // not InvalidTransaction
int submitted()
    // Number of transactions still waiting for completion
void cancelAll()
    // Cancel every pending transaction. The session takes no more after it
```

**Properties**:
- **Async**: Returns a CompletableFuture. The call itself waits until a committee member has answered, for 3 seconds at
  most
- **One order**: every replica applies the committed transactions in the same order

**Once at most**: a transaction names the view it is submitted in, and its committee puts it into a block once at most,
whoever offers it. No other view takes it. See [ADR-0022](adr/0022-a-transaction-executes-once.md).

**Integration Notes**:
- Obtained from `CHOAM.getSession()`
- `Mutator` (sql-state) builds the messages and submits them for you
- There is no transaction id to supply; the Session derives it from the signed transaction
- While a committee member refuses a submission (rate limited, buffer full, no committee, unreachable), the Session
  sends the same signed transaction again with backoff, until the timeout. Once a member has accepted it, the Session
  gives it to the next one as well if there is no result after 3 seconds, and again after 6, 12 and then every 24

**Example** (low-level):
<!-- example: session -->
```java
// Get the session from CHOAM
Session session = choam.getSession();

// Submit a transaction; Txn is com.hellblazer.delos.state.proto.Txn
var txn = Txn.newBuilder().setBatch(Mutator.batch("insert into users values (10, 'Carol')")).build();
CompletableFuture<int[]> result = session.submit(txn, Duration.ofSeconds(10));

// Wait for completion
int[] updateCounts = result.get(15, TimeUnit.SECONDS);
```

### What a submitted transaction is promised

Every replica applies the certified blocks in height order. A transaction is applied once or not at all.

- The session offers a transaction to one committee member after another until its result is there or the timeout is
  over. A member that takes it and then stops, or falls out of consensus, does not lose it.
- A transaction that its view did not execute never is. The session submits its content in the next view, as another
  transaction, and the future stays the same. View changes are routine: a view ends after `numberOfEpochs` epochs of
  `epochLength` consensus levels (`ProducerParameters.ethereal()`), by default 3 of 11, which with short batch intervals
  is a few seconds. A longer one ends early, though not before 3 epochs, if a member of its
  committee has left the group.
- A future that ends with the timeout does not say whether the transaction was applied, or still will be. Nor does one
  that is cancelled, as when the member stops, or takes up the state of a later checkpoint without the blocks before it.
- With `retries`, each attempt is another transaction. An attempt that timed out can be applied as well as the retry, in
  either order.
- A submitter's transactions are not applied in the order it submitted them. Each goes to the next committee member in
  turn.

An application that needs an effect exactly once has to arrange it: put its own identifier for the operation under a
unique key in the same batch, so that a second application fails as a whole (DDL is the exception: H2 commits it as it
runs), and resubmit until the effect is there to read.

---

## SQL-State: Replicated Database

**Module**: `sql-state` | **Package**: `com.hellblazer.delos.state`
**Purpose**: JDBC-accessible replicated SQL state machine

### SqlStateMachine

**Class**: `com.hellblazer.delos.state.SqlStateMachine`
**Purpose**: Replicated SQL database: written through consensus, read through JDBC

**Key Methods**:
```java
SqlStateMachine(Digest id, Digest group, String url, Properties info, File checkpointDirectory)
    // id: who this is, for the log
    // group: the id of the group. The salt of the database user is made from it, so all members give the same
    // url: the H2 JDBC URL of this node's database
SqlStateMachine(Digest id, String url, Properties info, File checkpointDirectory)
    // The same salt as every other state made this way

// For CHOAM's RuntimeParameters
TxnExec getExecutor()                                       // a TransactionExecutor
Function<ULong, File> getCheckpointer()
BiConsumer<HashedBlock, CheckpointState> getBootstrapper()

Mutator getMutator(Session session)
    // Writes: builds transactions and submits them through consensus
Connection newConnection()
    // Reads: a JDBC connection to this node's replica. It reads committed data, and it cannot
    // change the replica: writes, DDL, commit and advancing a sequence fail with SQLException
SqlStateMachine.Current getCurrentBlock()
    // Height and hash of the last block applied
void close()

// Mutator: each of these throws InvalidTransaction
CompletableFuture<int[]> execute(Batch statements, Duration timeout)        // Mutator.batch("...", "...")
CompletableFuture<int[]> execute(BatchUpdate update, Duration timeout)      // mutator.batchOf(sql, rows)
CompletableFuture<CallResult> execute(Call call, Duration timeout)          // mutator.call(sql, args...)
CompletableFuture<Boolean> execute(Migration migration, Duration timeout)   // Mutator.update(changeLog)

// Each also takes a number of retries: execute(x, retries, timeout)
```

`execute(x, timeout)` is `execute(x, 1, timeout)`. If the first attempt fails for any reason, a timeout included, `x` is
submitted again as a new transaction. The timeout applies to each attempt, and the first attempt may
still commit. Submit a statement that is not safe to run twice, such as `create table` or a keyed insert, with
`execute(x, 0, timeout)`; a submission that times out may still commit. A submission that cannot be built, for example
before CHOAM has a view, throws an unchecked `IllegalStateException` from `execute` itself. A call that was cancelled
and then retried reports `ExecutionException` of `CancellationException`.

**Properties**:
- **JDBC reads**: Standard Connection/Statement/ResultSet over committed data; the connections cannot write
- **Deterministic**: Same input sequence → same output on all replicas
- **Replicated**: Changes replicated to all nodes via CHOAM
- **Local reads**: Reads need no network; writes take a round of consensus

**Guarantees**:
- ACID semantics (Atomicity, Consistency, Isolation, Durability)
- Serializable isolation level (highest)
- All replicas reach identical state

**Integration Notes**:
- Typical: one SqlStateMachine per node
- Write with the `Mutator`, read with `newConnection()`

**Example**:
<!-- example: sql-state-machine -->
```java
// state and choam are built and started as in "Initialize Cluster" below
var mutator = state.getMutator(choam.getSession());

// No retries: neither statement is safe to run twice. A submission that times out may still commit
mutator.execute(Mutator.batch("create table users (id int primary key, name varchar(255))"), 0, Duration.ofSeconds(10))
       .get(15, TimeUnit.SECONDS);
var rows = mutator.batchOf("insert into users values (?, ?)", List.of(List.of(1, "Alice"), List.of(2, "Bob")));
mutator.execute(rows, 0, Duration.ofSeconds(10)).get(15, TimeUnit.SECONDS);

try (Connection conn = state.newConnection();
     Statement stmt = conn.createStatement();
     ResultSet rs = stmt.executeQuery("select id, name from users order by id")) {
    while (rs.next()) {
        System.out.println(rs.getInt(1) + ": " + rs.getString(2));
    }
}

// Shutdown
choam.stop();
state.close();
```

---

## Cryptography: Identifiers and Signatures

**Module**: `cryptography` | **Package**: `com.hellblazer.delos.cryptography`
**Purpose**: Self-describing digests and signatures

### Digest

**Class**: `com.hellblazer.delos.cryptography.Digest`
**Purpose**: Algorithm-agnostic content identifier (hash)

**Key Methods**:
```java
Digest DigestAlgorithm.digest(byte[]... content)
    // Hash content. DigestAlgorithm.DEFAULT is BLAKE2B_256

byte[] getBytes()
    // The hash bytes only, without the algorithm

DigestAlgorithm getAlgorithm()

Digeste toDigeste()
static Digest from(Digeste digeste)
    // Protobuf form, which carries the algorithm

static String QualifiedBase64.qb64(Digest digest)
static Digest QualifiedBase64.digest(String qb64)
    // Text form, which carries the algorithm

boolean equals(Object o)
int compareTo(Digest other)
```

**Properties**:
- **Immutable**: Cannot be modified
- **Self-Describing**: `toDigeste()` and `qb64` carry the algorithm; `getBytes()` is the hash alone
- **Comparable**: Implements Comparable<Digest>
- **Serializable**: Safe for JSON, storage

**Guarantees**:
- Same content → same digest (deterministic)
- Different algorithms → different digests
- Algorithm cannot be spoofed

**Integration Notes**:
- Use for transaction IDs, event IDs, content addresses
- Use DigestAlgorithm.DEFAULT (BLAKE2B_256) for new code

**Example**:
<!-- example: digest -->
```java
// Create a digest of content
Digest d = DigestAlgorithm.DEFAULT.digest("hello".getBytes(StandardCharsets.UTF_8));

// Store the text form in JSON
String encoded = QualifiedBase64.qb64(d);
String json = "{\"contentId\": \"" + encoded + "\"}";

// Later: recreate from the text form
Digest d2 = QualifiedBase64.digest(encoded);

// Both are equal
assert d.equals(d2);
```

---

### Signer / Verifier

**Classes**: `com.hellblazer.delos.cryptography.Signer`, `Verifier`
**Purpose**: Digital signature creation and verification

**Key Methods**:
```java
// Signer interface
JohnHancock sign(byte[]... content)
    // Sign the content blocks, in order
JohnHancock sign(String content)
SignatureAlgorithm algorithm()

// Verifier interface
boolean verify(JohnHancock signature, byte[]... content)
    // true if the signature is valid for the content
boolean verify(JohnHancock signature, String content)
```

**Properties**:
- **Deterministic**: Same content → same signature
- **Fast**: Ed25519 < 0.1ms per signature
- **Standard**: Uses RFC 8032 (Ed25519)

**Guarantees**:
- Existential unforgeability (can't forge signature)
- Non-repudiation (signer cannot deny)

**Example**:
<!-- example: signer -->
```java
// Create a key pair, a signer and a verifier
KeyPair keys = SignatureAlgorithm.DEFAULT.generateKeyPair();
Signer signer = new Signer.SignerImpl(keys.getPrivate(), ULong.valueOf(0)); // key event sequence number
Verifier verifier = new Verifier.DefaultVerifier(keys.getPublic());

// Sign content
byte[] message = "transaction data".getBytes(StandardCharsets.UTF_8);
JohnHancock signature = signer.sign(message);

// Verify the signature
if (verifier.verify(signature, message)) {
    System.out.println("Signature valid");
}
```

---

## Memberships: Cluster Context

**Module**: `memberships` | **Package**: `com.hellblazer.delos.context`
**Purpose**: Membership model and cluster context

### Context<T>

**Interface**: `com.hellblazer.delos.context.Context<T>`
**Purpose**: Abstraction representing cluster membership and node relationships

**Key Methods**:
```java
Digest getId()

Stream<T> allMembers()
    // Every member the context tracks

T getMember(Digest memberID)
    // Look up a member by ID. Returns: null if not found

boolean isMember(Digest digest)

int size()
    // Active and offline members
int cardinality()
    // Maximum cardinality, which sizes the rings

short getRingCount()
int toleranceLevel()
    // Number of faulty rings tolerated
int majority()
    // getRingCount() - toleranceLevel()

SequencedSet<T> bftSubset(Digest hash)
    // The successors of hash on each ring
```

**Properties**:
- **Live**: A View's context changes as members join and leave
- **Quorum-Aware**: Knows majority size
- **Byzantine-Safe**: Supports 3f+1 model

**Integration Notes**:
- Created by Fireflies (membership service)
- Passed to CHOAM and Ethereal
- Refreshed periodically via gossip

**Example**:
<!-- example: context -->
```java
// The context of a Fireflies View (built as in Pattern: Initialize Cluster)
var context = view.getContext();

// Cluster info
System.out.println("Members: " + context.size() + " of " + context.cardinality());
System.out.println("Rings: " + context.getRingCount() + ", majority: " + context.majority());

// How many faulty rings the context tolerates
System.out.println("Tolerance: " + context.toleranceLevel());
```

---

## Stereotomy: KERI Identity

**Module**: `stereotomy` | **Package**: `com.hellblazer.delos.stereotomy`
**Purpose**: Key Event Receipt Infrastructure (KERI) for decentralized identity

### Stereotomy

**Class**: `com.hellblazer.delos.stereotomy.Stereotomy`
**Purpose**: KERI identity management operations

**Key Methods**:
```java
ControlledIdentifier<SelfAddressingIdentifier> newIdentifier()
<T extends Identifier> ControlledIdentifier<T> newIdentifier(IdentifierSpecification.Builder<T> spec)
    // Create a new identity; the specification sets keys and thresholds

<D extends Identifier> ControlledIdentifier<D> controlOf(D identifier)
    // The controller of an identifier whose keys this node holds

KeyState getKeyState(EventCoordinates coordinates)
Verifier getVerifier(KeyCoordinates coordinates)

// ControlledIdentifier
Void rotate()
Void rotate(RotationSpecification.Builder spec)
    // Append a rotation event: new signing keys
Signer getSigner()
List<EventWithAttachments> getKerl()
    // The identifier's key events
```

**Properties**:
- **Decentralized**: No central certificate authority
- **Verifiable**: All operations are cryptographically signed
- **Append-Only**: KERL is immutable log
- **Non-Repudiation**: Signer cannot deny operations

**Integration Notes**:
- KERI is foundational to identity in Delos
- Identifiers are used by Gorgoneion for node attestation
- KERL is replicated via Thoth DHT

**Example**:
<!-- example: stereotomy -->
```java
// In-memory key store and KERL, for tests
var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
Stereotomy stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, new SecureRandom());

// Create a KERI identity and rotate its keys
ControlledIdentifier<SelfAddressingIdentifier> node1 = stereotomy.newIdentifier();
node1.rotate();

// Later: its controller, and its current key state
var controlled = stereotomy.controlOf(node1.getIdentifier());
KeyState keyState = kerl.getKeyState(node1.getIdentifier());
```

---

## Gorgoneion: Identity Attestation

**Module**: `gorgoneion` | **Package**: `com.hellblazer.delos.gorgoneion`
**Purpose**: Identity bootstrapping and credential validation

### Gorgoneion

**Class**: `com.hellblazer.delos.gorgoneion.Gorgoneion`
**Purpose**: Node attestation and credential validation

**Key Methods**:
```java
// The admitting node: Gorgoneion.builder()
Builder verifier(Predicate<SignedAttestation> verifier)                  // accept or reject an attestation
Builder provisioner(BiFunction<Credentials, Validations, Any> provisioner) // what an admitted node is given
Builder parameters(Parameters parameters)                                // Parameters.newBuilder().setKerl(kerl).build()
Builder member(ControlledIdentifierMember member)
Builder context(Context<Member> context)
Builder observer(ProtoEventObserver observer)                            // receives the validated KERLs
Builder router(Router router)
Gorgoneion build()
void close()

// The joining node: GorgoneionClient (module gorgoneion-client)
GorgoneionClient(ControlledIdentifierMember member, Function<SignedNonce, Any> attester, Clock clock,
                 Admissions client)
BootstrapResult apply(Duration timeout)
    // Success(establishment), PartialSuccess(credentials, cause) or Failure(cause)
BootstrapResult retryRegistration(Credentials credentials, Duration timeout)
```

**Properties**:
- **Byzantine-Safe**: Requires threshold of witness signatures
- **Replay-Protected**: Only the identifier that the credentials are for can register with them, see below
- **Timestamp-Validated**: Clock skew tolerance

**Integration Notes**:
- Used at cluster startup for node authentication
- `register` compares the caller with the identifier in the credentials. A router with MTLS and a validator that goes by the
  key logs (`StereotomyValidator`) has the caller prove that it has keys of this identifier. With
  `CertificateValidator.NONE`, or a router without TLS, the caller only claims it. Then whoever has the credentials can
  use them with another member while the nonce is young
- Each member also refuses credentials that it has taken before, as long as its cache has them. The members do not tell each
  other, so the same applicant can register again with another one, which admits nobody else
- Timestamp tolerance: 5 seconds (default)

**Example**:
<!-- example: gorgoneion -->
```java
// Admitting node
var gorgoneion = Gorgoneion.builder()
                           .verifier(attestationVerifier)   // checks the platform's attestation
                           .provisioner((credentials, validations) -> provisioning)
                           .parameters(Parameters.newBuilder().setKerl(kerl).build())
                           .member(member)
                           .context(context)
                           .observer(observer)
                           .router(router)
                           .build();

// Joining node. admissions is its Admissions connection to a Gorgoneion member
var client = new GorgoneionClient(joiner, nonce -> attestationFor(nonce), Clock.systemUTC(), admissions);
switch (client.apply(Duration.ofSeconds(60))) {
    case BootstrapResult.Success success -> System.out.println("Admitted: " + success.establishment());
    case BootstrapResult.PartialSuccess partial ->
        client.retryRegistration(partial.credentials(), Duration.ofSeconds(60));
    case BootstrapResult.Failure failure -> System.out.println("Not admitted: " + failure.cause());
}
```

---

## Tron: Finite State Machines

**Module**: `tron` | **Package**: `com.chiralbehaviors.tron`
**Purpose**: Type-safe FSM framework using Java Enums

### Fsm<Context, Transitions>

**Class**: `com.chiralbehaviors.tron.Fsm<Context, Transitions>`
**Purpose**: Type-safe state machine execution

**Key Methods**:
```java
static <Context, Transitions> Fsm<Context, Transitions> construct(Context context,
        Class<Transitions> transitions, Enum<?> initialState, boolean sync)
    // sync: true if more than one thread fires transitions

Transitions getTransitions()
    // Fire events by calling methods on this

Transitions getCurrentState()
Transitions getPreviousState()
Context getContext()

Transitions push(Transitions state)
    // From a transition: save the current state and enter another
Transitions pop()
    // From a transition: return to the saved state
```

**Properties**:
- **Type-Safe**: Compile-time safety via generics
- **Enum-Based**: States are Java Enum values
- **Action-Based**: Entry/exit actions via annotations
- **Stack-Based**: Supports hierarchical states via push/pop

**Integration Notes**:
- States are Java Enums with @Entry/@Exit annotations
- `Context` is the application's own type; `Transitions` is the interface its states implement
- Typically used for workflow state machines

**Example**:
<!-- example: fsm -->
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

// Create the FSM and fire events
var fsm = Fsm.construct(order, OrderFsm.class, OrderState.PENDING, true);
fsm.getTransitions().ship();
fsm.getTransitions().deliver();

assert fsm.getCurrentState() == OrderState.DELIVERED;
```

---

## Delphinius: Relation-Based Access Control

**Module**: `delphinius` | **Package**: `com.hellblazer.delos.delphinius`
**Purpose**: Google Zanzibar-style relation-based access control

### Oracle

**Class**: `com.hellblazer.delos.delphinius.Oracle`
**Purpose**: Query authorization relationships

**Key Methods**:
```java
// Oracle is an interface. DirectOracle(Connection) works on a local database
CompletableFuture<Asserted> add(Assertion assertion)
    // Also adds the subject and object if they are new
CompletableFuture<ULong> delete(Assertion assertion)
CompletableFuture<ULong> map(Subject parent, Subject child)
    // map(alice, editors): alice is one of the editors.
    // Also map(Relation, Relation) and map(Object, Object)

boolean check(Assertion assertion) throws SQLException
boolean check(Assertion assertion, ULong timestamp) throws SQLException
    // No history of mappings is kept: unless a grant to exactly this subject on exactly this object was open then,
    // this throws PastCheckRefusedException when a mapping, or the grants of a deleted subject or object, were
    // overwritten after the timestamp. batchCheck and checkContentChange refuse the same way.
    // A timestamp this member has not come to, as that of a write it has not applied yet, throws
    // FutureCheckRefusedException, from batchCheck too: ask again later. checkContentChange denies with INVALID_ZOOKIE
List<Subject> expand(Object object) throws SQLException
    // Every subject that check accepts for the object, asserted directly or through a mapping
List<Subject> read(Object... objects) throws SQLException
    // Direct subjects of the objects

// Values
static Namespace namespace(String name)
Subject namespace.subject(String name)
Object namespace.object(String name, Relation relation)
Relation namespace.relation(String name)
Assertion subject.assertion(Object object)
```

**Properties**:
- **Expressive**: Supports complex relationships
- **Scalable**: Efficient queries via ZanziBar algorithm
- **Consistent**: Strong consistency across replicas
- **Audit-Trail**: All operations logged

**Integration Notes**:
- Used for application-level authorization
- Relations stored in replicated SQL-State
- Typically queried for each API call

**Example**:
<!-- example: oracle -->
```java
// connection: a database holding the delphinius schema (/delphinius/initialize.xml, Liquibase)
Oracle oracle = new DirectOracle(connection);

var documents = Oracle.namespace("Document");
var users = Oracle.namespace("User");

// Alice is one of the editors, and editors may edit document doc-1
var alice = users.subject("alice");
var editors = users.subject("editors");
oracle.map(alice, editors).get();
var doc1 = documents.object("doc-1", documents.relation("edit"));
oracle.add(editors.assertion(doc1)).get();

// Check authorization
if (oracle.check(alice.assertion(doc1))) {
    System.out.println("Alice can edit the document");
}

// Everyone who can edit it, directly or through a mapping
var whoCanEdit = oracle.expand(doc1);
```

---

## Fireflies: Byzantine Membership

**Module**: `fireflies` | **Package**: `com.hellblazer.delos.fireflies`
**Purpose**: Byzantine fault-tolerant membership service

### View

**Class**: `com.hellblazer.delos.fireflies.View`
**Purpose**: Cluster membership view and gossip management

**Key Methods**:
```java
void start(CompletableFuture<Void> onJoin, Duration gossip, List<Seed> seeds)
    // Join through the seeds, or bootstrap if there are none, and start gossip.
    // Also start(Runnable, Duration, List<Seed>).
    // A View that has been stopped cannot be started again

void stop()
    // Stop gossip and membership service, for good

DynamicContext<Participant> getContext()
    // Get current membership context
    // Updated by gossip protocol

Digest getCurrentViewId()
    // Identifier of the current view as last announced to listeners,
    // or the bootstrap identifier before the first view

void register(String key, Consumer<ViewChange> listener)
    // Notify the listener of each view change, one at a time and in install
    // order, replacing any listener under that key

void deregister(Consumer<ViewChange> listener)
    // Remove the listener under every key it is registered with
```

**Properties**:
- **Gossip-Based**: Uses probabilistic infection spreading
- **Byzantine-Safe**: Detects and excludes Byzantine nodes
- **Self-Healing**: Recovers from view changes
- **Adaptive**: Adjusts gossip rate based on cluster state

**Integration Notes**:
- Typically started early in application lifecycle
- Context passed to CHOAM and Ethereal
- Metrics available for monitoring

**Example**:
```java
// Create the node's View. The routers carry gossip (router) and join requests (gateway)
DynamicContext<View.Participant> membership = DynamicContext.<View.Participant>newBuilder().build();
var view = new View(membership, member, endpoint, EventValidation.NONE, verifiers, router,
                    Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null);

// Be told of each view change
view.register("app", viewChange -> System.out.println("View " + viewChange.diadem() + " with "
    + viewChange.context().size() + " members, left: " + viewChange.leaving()));

// Join through the seeds; an empty list bootstraps a new cluster
view.start(() -> System.out.println("Joined"), Duration.ofMillis(5), seeds); // List<View.Seed>

// The View's context, with a bias of 3 or more
var context = view.getContext();
```

---

## Ethereal: Byzantine Consensus

**Module**: `ethereal` | **Package**: `com.hellblazer.delos.ethereal`
**Purpose**: Aleph-BFT asynchronous atomic broadcast

### Ethereal

**Class**: `com.hellblazer.delos.ethereal.Ethereal`
**Purpose**: Byzantine consensus protocol execution

**Key Methods**:
```java
Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
         Consumer<Integer> newEpochAction, String label, Verifier[] verifiers)
    // Config.newBuilder().setnProc(n).setPid(pid).setSigner(signer).build()
    // ds supplies the data to order: ByteString getData()
    // blocker receives each ordered batch; the flag marks the last one

void start()
void stop()
void completeIt()

Processor processor()
    // The gossip side: give it to ChRbcGossip, which exchanges units with the other members
```

**Properties**:
- **Asynchronous**: No clock assumptions
- **Byzantine-Safe**: 3f+1 nodes tolerate f Byzantine
- **Atomic**: All-or-nothing commitment
- **Fair**: All nodes' messages get included

**Guarantees**:
- Safety: All correct nodes commit same sequence
- Liveness: All correct messages eventually commit (1/3 not Byzantine)

These describe the units inside one running Ethereal instance. CHOAM ends instances and starts new ones, and they are
not promises about a CHOAM transaction: see [What a submitted transaction is promised](#what-a-submitted-transaction-is-promised).

**Integration Notes**:
- Usually called via CHOAM (not directly)
- Used by CHOAM to order transactions
- Metrics available for monitoring

---

## API Discovery

### Related Resources

**Module READMEs**:
- [Cryptography](../cryptography/README.md) - Full Digest/Signature API
- [CHOAM](../choam/README.md) - Committee consensus details
- [SQL-State](../sql-state/README.md) - State machine details
- [Fireflies](../fireflies/README.md) - Membership protocol
- [Tron](../tron/README.md) - FSM framework details
- [Delphinius](../delphinius/README.md) - Access control details

**Test Examples**:
- `src/test/java/com/hellblazer/delos/*/` - Working examples
- See specific test classes for API usage patterns

**Javadoc**:
Generate and browse Javadoc for implementation details:
```bash
./mvnw javadoc:javadoc
open target/site/apidocs/index.html
```

---

## Common Patterns

### Pattern: Initialize Cluster

Each node runs this. `seeds` is a `List<View.Seed>`: the first node of a new cluster passes an empty list and
bootstraps it; every other node names a member that is already running.

<!-- example: initialize-cluster-imports -->
```java
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.fireflies.Parameters; // CHOAM's Parameters is written out in full
```

<!-- example: initialize-cluster -->
```java
// 1. Membership: the node's View. It is started in step 3, once CHOAM listens to it
// A View needs a bias of 3 or more: four members then have four rings and can form a committee
DynamicContext<View.Participant> membership = DynamicContext.<View.Participant>newBuilder()
                                                            .setBias(3)
                                                            .setpByz(0.1)
                                                            .setCardinality(4)
                                                            .build();
var view = new View(membership, member, endpoint, EventValidation.NONE, verifiers, router,
                    Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null);

// 2. The replicated database
var url = "jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1".formatted(member.getId());
var state = new SqlStateMachine(member.getId(), url, new Properties(), checkpointDir);

// 3. Replication over it. CHOAM runs consensus (Ethereal) itself
var choamParams = com.hellblazer.delos.choam.Parameters.newBuilder()
                                                       // Only as these members keep nothing, and never restart
                                                       .setFoundWithoutStore(true)
                                                       // Gossip timings for members in one process, as the tests use
                                                       .setGossipDuration(Duration.ofMillis(10))
                                                       .setProducer(ProducerParameters.newBuilder()
                                                                                      .setGossipDuration(Duration.ofMillis(10))
                                                                                      .setBatchInterval(Duration.ofMillis(15))
                                                                                      .build());
choamParams.getProducer().ethereal().setSigner(member);
// Who forms the first block: at least four members, the same on every node. Work this out once for a group that is to
// last, and give every node that one: see Founding.toProto and Founding.from
choamParams.setFounding(new Founding(founders, choamParams.settings(joins -> genesis), nonce));
var choam = new CHOAM(choamParams.build(RuntimeParameters.newBuilder()
                                                         .setContext(view.getContext())
                                                         .setMember(member)
                                                         .setCommunications(router)
                                                         .setProcessor(state.getExecutor())
                                                         .setRestorer(state.getBootstrapper())
                                                         .setCheckpointer(state.getCheckpointer())
                                                         .setGenesisData(joins -> genesis) // List<Transaction>
                                                         .build()));

// Register before the View starts: CHOAM learns the membership from the view changes
view.register("choam", choam::rotateViewKeys);
router.start();  // carries gossip and consensus
gateway.start(); // carries join requests
var joined = new CompletableFuture<Void>();
view.start(joined, Duration.ofMillis(5), seeds); // empty on the first node
joined.get(60, TimeUnit.SECONDS);

// 4. This node has joined: start consensus. Genesis forms once enough members have joined
choam.start();

// When choam.active() is true the application is ready: write with a Mutator, read with state.newConnection()
```

### Pattern: Submit Transaction

<!-- example: submit-transaction -->
```java
var mutator = state.getMutator(choam.getSession());

// Writes go through consensus. The future completes when this node has applied the transaction.
// No retries: a keyed insert is not safe to run twice, and a submission that times out may still commit
var insert = mutator.batchOf("insert into users values (?, ?)", List.of(List.of(id, name)));
int[] updateCounts = mutator.execute(insert, 0, Duration.ofSeconds(10)).get(15, TimeUnit.SECONDS);
```

### Pattern: Query Read-Only Data

<!-- example: query -->
```java
// Reads come from the local replica, without consensus. The connection cannot write
try (Connection conn = state.newConnection();
     Statement stmt = conn.createStatement();
     ResultSet rs = stmt.executeQuery("select id, name from users")) {

    while (rs.next()) {
        int id = rs.getInt(1);
        String name = rs.getString(2);
    }
}
```

---

## Error Handling

### Common Exceptions

| Exception | Cause | Handling |
|-----------|-------|----------|
| `IllegalStateException`, thrown by the call (cause `InvalidTransaction`) | `Mutator.execute`, or `Session.submit` with retries, could not build the submission, e.g. no view yet | Wait until CHOAM is active, then retry |
| `InvalidTransaction`, thrown by the call | The same, from the two-argument `Session.submit` | As above |
| `CancellationException` from `get` | `cancelAll()`, as when the member stops, or a checkpoint taken up without the blocks before it, with no retries | It may still be applied, and a retry can apply it twice: check first |
| `ExecutionException` of `CancellationException` | The same, when the call had retries | Check whether it was applied before retrying |
| `ExecutionException` of `TransactionFailed` | More members than can be faulty refused it as invalid, or no member asked within the timeout took it: each refused, was full, had halted, was behind or could not be connected to | Correct the submission, or retry later. A faulty member can refuse it and have it applied all the same |
| `ExecutionException` of `TimeoutException` | Not completed within the timeout, and a member may have taken it: it said so, or was asked and its answer did not come | It may still commit: check before retrying, check cluster health |
| `ExecutionException` of `RuntimeException` | The statement failed when executed. The message is H2's, normalized; the cause is not an `SQLException` | Fix the statement |

With retries, the exception reported is the last attempt's, and an earlier attempt may have committed. See
[What a submitted transaction is promised](#what-a-submitted-transaction-is-promised).

### Example: Handle Failures

<!-- example: handle-failures -->
```java
try {
    var insert = Mutator.batch("insert into users values (20, 'Dan')");
    mutator.execute(insert, 0, Duration.ofSeconds(10)).get(15, TimeUnit.SECONDS);
} catch (CancellationException e) {                   // first: it is an IllegalStateException
    log.warn("Cancelled: this member stopped, or skipped blocks", e);
} catch (InvalidTransaction | IllegalStateException e) {
    log.warn("Not submitted", e);                       // e.g. CHOAM has no view yet
} catch (ExecutionException e) {
    log.error("Failed", e.getCause());                  // TransactionFailed, TimeoutException or a failed statement
} catch (TimeoutException e) {
    log.error("No result yet: it may still commit", e);
} catch (InterruptedException e) {
    Thread.currentThread().interrupt();
}
```

---

## API Versioning

**Stability**:
- ✅ **Stable** (production): CHOAM, SqlStateMachine, Digest, Context, Gorgoneion
- ⚠️ **Beta** (likely to change): Ethereal, Fireflies (low-level tuning)
- ◇ **Experimental** (changing): Thoth, Leyden

**Deprecation**: Deprecated APIs are marked with `@Deprecated` and documented in release notes.

---

## Support & Questions

**API Questions**:
1. Check module README for detailed documentation
2. Search test files for usage examples
3. Read Javadoc comments in source code
4. Check [ARCHITECTURE.md](ARCHITECTURE.md) for architectural context

**Bug Reports**: Include your API usage, expected behavior, and actual behavior.

---

Last Updated: 2026-01-09
Status: Phase 2.3 (API Reference)
Epic: Delos-aj2 (Developer Enablement)
Lines: 640+
