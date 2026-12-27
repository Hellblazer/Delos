# Witness Service

Collects the signatures of witnesses on KERI key events, and aggregates them into receipts. Experimental.

## Overview

- **Aggregation** of BLS signatures in a tree, which narrows down who sent a bad one
- **Recursive proofs** that chain the receipts of several epochs
- **Detectors** that score suspicious members
- **Rotation of BLS keys** with a grace period, in which the old key still counts
- **Receipt stores** in memory or in a database, with optional compression (LZ4, ZSTD)

## Core Components

### Aggregation (`aggregation/`)

**HierarchicalAggregator**: Multi-level signature aggregation
- Leaf nodes isolate Byzantine signers
- Commitment-based aggregation across tree levels

**SignatureAccumulator**: Receipt collection and coordination
- Threshold-based trigger for aggregation
- Byzantine detection and quorum validation
- Metrics instrumentation (arrival timing, Byzantine detection)

**BLSMetrics**: Performance and Byzantine tracking
- Signature processing latency
- Byzantine signer detection rates
- Threshold recalculation overhead
- Buffer drain timing

### Recursive Aggregation (`aggregation/recursive/`)

**RecursiveAggregationBuilder**: Fluent API for cross-epoch proofs
- Builder pattern for composing recursive proofs
- Epoch chaining and validation

**ChainAggregator**: Async service for epoch aggregation
- Background aggregation of epoch chains
- Resource-aware scheduling

**EpochTransitionValidator**: Validates epoch transitions
- Ensures valid state progression
- Detects Byzantine epoch violations

**RecursiveProofValidator**: BLS verification for recursive proofs
- Cross-epoch proof verification
- TemporalByzantineIsolator integration for anomaly detection

### Compression (`aggregation/compression/`)

**ProofCompressionCodec**: Pluggable compression strategies
- `NONE`: No compression
- `FAST`: LZ4 codec
- `BEST`: ZSTD codec
- Automatic fallback on decompression failure

### Storage (`aggregation/storage/`)

**ReceiptStore<T>**: Generic receipt storage interface
- Thread-safe operations (lock-free reads, atomic writes)
- "First Write Wins" idempotency semantics
- AggregateReceiptStore and RecursiveReceiptStore specializations

**Implementations**:
- `InMemoryAggregateReceiptStore`: In-memory (backward compatible)
- `InMemoryRecursiveReceiptStore`: Recursive receipts in-memory
- `JdbcAggregateReceiptStore`: JDBC with LRU cache (1000 entries, 1-hour TTL default)
- `JdbcRecursiveReceiptStore`: JDBC for recursive receipts
- `ReceiptStoreFactory`: Configuration-driven store creation

### Detection (`detection/`)

`ByzantineDetectorCoordinator` runs the detectors and combines their scores, from 0 to 1. High scores can lead to a new
key for the member or a change of the view.

| Detector | Looks for |
|----------|-----------|
| `EquivocationDetector` | Different statements about the same thing |
| `TimingAttackDetector`, `TimingAnomalyDetector` | Unusual times |
| `CoalitionDetector` | Members that misbehave together |
| `ReplayProtectionDetector` | Messages sent again |
| `RateAnomalyDetector` | Unusual rates |
| `SignatureAnomalyDetector` | Bad signatures |

The scores are heuristics. How often they accuse an honest member has not been measured outside the tests.

### Key Rotation (`validation/`)

**KeyRotationOrchestrator**: 3-phase lifecycle management
- INITIATED → PRE_ROTATION → GRACE_PERIOD → ACTIVATED
- Concurrent rotation prevention per member
- Metrics recording for all transitions

**BLSKeyRotationLookup**: Dual-key validation
- Active key verification
- Deprecated key acceptance during grace period
- Post-expiration rejection

**WitnessSignatureValidator**: Dual-key integration
- Primary: KeyState-based validation
- Secondary: KeyLookup grace period fallback
- Dual-key validation metrics

### Bootstrap (`WitnessBootstrap.java`)

**WitnessBootstrap**: Integrated initialization
- Creates all components from configuration
- Wires Byzantine detection framework
- Initializes key rotation orchestration
- Starts storage persistence

```java
var bootstrap = new WitnessBootstrap(config);
bootstrap.start(firefliesContext);

// Access components
var receipts = bootstrap.getReceiptManager();
var detector = bootstrap.getByzantineCoordinator();
var keyRotation = bootstrap.getKeyRotationOrchestrator();
```

## Usage Patterns

### Receipt Persistence

```java
// Create store via factory
var config = new WitnessReceiptConfiguration(
    StoreType.JDBC,          // or MEMORY
    CompressionConfig.BEST,
    true,                    // with a cache
    1000,                    // receipts in the cache
    60                       // minutes that they stay there
);
var store = ReceiptStoreFactory.createAggregateReceiptStore(config, dataSource, null);

// Store with idempotent semantics (First Write Wins)
store.store("event-key", receipt);  // idempotent - no overwrite

// Retrieve
var result = store.retrieve("event-key");

// Query by epoch
var receipts = store.listByEpoch(5);
```

## Testing

### Contract Tests

Extend `ReceiptStoreContract` for new implementations:

```java
class MyReceiptStoreTest extends ReceiptStoreContract<MyReceipt> {
    @Override
    protected ReceiptStore<MyReceipt> createStore() {
        return new MyReceiptStore();
    }
    // Validates: thread-safety, idempotency, null handling, etc.
}
```

### Integration Tests

See `WitnessReceiptManagerIntegrationTest` for full workflow:
- Receipt collection → aggregation → compression → storage → retrieval
- Byzantine failure handling
- Multi-backend verification

## Configuration

**WitnessReceiptConfiguration**:
```java
new WitnessReceiptConfiguration(
    StoreType.JDBC,          // or MEMORY
    CompressionConfig.BEST,
    true,                    // with a cache
    1000,                    // receipts in the cache
    60                       // minutes that they stay there
)
```

**Database Setup** (JDBC):
- Liquibase migrations: `db/changelog/db.changelog-master.yaml`
- Tables: `aggregate_receipts`, `recursive_receipts` with indexed lookups
- The service does not create them: run the change log before it starts
- H2 or PostgreSQL

**What a restart keeps**: the aggregate receipts of BLS signatures, if `WitnessBootstrap` has all three of
`withMigrationPhase(DUAL or BLS_ONLY)`, a configuration with the store `JDBC`, and `withDataSource`. Without a database
the newest 10,000 are kept in memory. An event whose receipt is gone counts as not witnessed, and can be witnessed again.
Ed25519 signatures, all that the service takes unless told otherwise, stay in memory and are never stored. Nothing is
written to the CHOAM log, so a collection under way is lost.

The service does not gather signatures itself. The program around it gives them to `bootstrap.getReceiptManager()`.

- BLS signatures (`addBLSSignature`) are of `WitnessContext.signedBy(event)`, which holds all the coordinates of the event.
  One counts only if the member has the seat given in the committee of the event, its key is registered, and the signature
  verifies.
- Ed25519 signatures (`addSignature`), the only ones taken unless told otherwise, are not checked at all. The program has to
  verify them, and that they are of witnesses.

The BLS keys are in `bootstrap.getCommitteeKeys()`, or in the store given to `withCommitteeKeys`. A `KeyRegistrationService`
checks that whoever sends a key has its secret, and not that this is the member named. Register only a key that is known to
come from the member. The store in memory is empty after a restart. Until the keys are registered again, receipts from
before do not verify.

The committee of an event follows the view. If it changes while signatures are collected, they are dropped and have to be
brought again. A receipt that is complete verifies only as long as the event has the same committee.

A program that makes its own `WitnessReceiptManager` and starts the service with it gives the stores to that one: the
configuration and the data source of the bootstrap are not used then. A manager used without the service checks nothing
unless it is given `setSignatureCheck`.

## Related

- `docs/`: design papers. The ones named after a phase are records of the work at the time, not of the module as it is
- [Stereotomy](../stereotomy/README.md), whose events are witnessed
- [Fireflies](../fireflies/README.md), which gives the committee
